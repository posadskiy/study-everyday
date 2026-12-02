# Session 2 — Workflow vs activity

Temporal splits your program into two kinds of code with opposite rules. This session explains why
the split exists, using the repository's real `RefundWorkflow`, and runs it on a real server.

## Setup

```bash
# terminal 1: the server (Web UI on http://localhost:8233)
temporal server start-dev

# terminal 2: your worker
cd architecture/orchestration/payment-disputes
mvn -q spring-boot:run
```

The dev server keeps state in memory; stopping it forgets everything, which is fine for labs.

Five words you need now; later sessions go deeper:

- **Server** (terminal 1) stores the state of every workflow and hands out work. It never runs your
  code.
- **Worker** (terminal 2) is your process. It connects to the server, polls for work, runs your
  code and reports results.
- **Task queue** is a named list of work on the server that workers poll. Ours is
  `refund-task-queue`.
- **Event history** is the server's append-only log of one workflow execution (session 3).
- **Workflow ID** names an execution, e.g. `refund-s2-1`. Each start under an ID is a run, with its
  own run ID.

## The code

[`RefundWorkflowImpl`](../payment-disputes/src/main/java/com/posadskiy/orchestration/payment/refund/RefundWorkflowImpl.java):

```java
private final RefundActivities activities =
    Workflow.newActivityStub(RefundActivities.class,
        ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofSeconds(30))
            .setRetryOptions(RetryOptions.newBuilder()
                .setMaximumAttempts(5)
                .setInitialInterval(Duration.ofMillis(200))
                .setBackoffCoefficient(2.0)
                .build())
            .build());

public RefundResult process(RefundRequest request) {
    activities.validate(request);
    String reservationId = activities.reserveFunds(request);
    String pspRef = activities.submitToPsp(request, reservationId);
    activities.postLedger(request, pspRef);
    activities.notifyCustomer(request, pspRef);
    return new RefundResult(request.refundId(), COMPLETED, pspRef);
}
```

It reads like the naive refund from session 1, and that is the point: the code stays ordinary, and
the engine makes it survive crashes.

`activities` is not your implementation. It is a proxy. Calling `activities.validate(request)` does
not run `validate`; it tells the SDK "schedule activity Validate with this argument". The server
puts that on a task queue, some worker runs the real method, and the result comes back. The
workflow code only looks like it made a method call.

`ActivityOptions` is the contract for how the engine handles each call: one attempt may take 30 s,
at most 5 attempts, waits of 200, 400, 800, 1600 ms between them. The retrying is done by the
engine, not by a loop in your code. Session 6 covers how to choose these numbers.

## Why there are two kinds of code

After a crash the engine must rebuild the workflow's in-memory state on another machine. It does
not snapshot memory. It re-runs your workflow code from the start and feeds every call the result
that was recorded the first time. That only works if the workflow code is a pure function of its
input and those recorded results. So the program is split:

- **Workflow code** makes decisions: order of steps, branches, waiting. It may run many times (every
  replay), so it must be **deterministic**: same input and same recorded results, same behaviour.
  No I/O, no clock, no random, no threads, except through `Workflow.*` APIs that record the value.
- **Activity code** touches the world: HTTP calls, database writes, e-mails. Its result is recorded
  once and replayed afterwards. An activity can run more than once (retries, crashes), so it must
  be **idempotent**: running it twice has the same effect as once.

Workflow deterministic, activity idempotent. Nearly every bug in this module breaks one of the two.

A quick test for any line of workflow code: if it ran twice, an hour apart, could the answer differ
or a second effect happen? `Instant.now()`, `UUID.randomUUID()`, a REST call, reading a feature
flag: yes, so they go into an activity or a `Workflow.*` equivalent (`Workflow.currentTimeMillis()`,
`Workflow.randomUUID()`). `if (amount > 10_000)`: no, it belongs in the workflow.

## Under the hood

A worker is a gRPC client with two loops. One long-polls the server for workflow tasks
(`PollWorkflowTaskQueue`), the other for activity tasks (`PollActivityTaskQueue`); a poll hangs up
to a minute until work arrives. A workflow task carries the workflow's event history. The Java SDK
runs your workflow method on its own thread under a deterministic scheduler: only one workflow
thread runs at a time, and a call such as `activities.submitToPsp(...)` does not run anything. It
records a `ScheduleActivityTask` command and parks the thread on a promise. When every thread is
parked, the SDK sends the commands back (`RespondWorkflowTaskCompleted`) and keeps the parked state
in a cache, so the next task for this workflow (sent to the same worker's "sticky" queue) carries
only the new events instead of the whole history.

An activity task is plain RPC turned around: the worker gets the activity name and serialized
arguments, calls your Spring bean (`RefundActivitiesImpl`) with ordinary Java, and reports
`RespondActivityTaskCompleted` or `Failed`. Timeouts and retries live on the server, not in the
worker: the server holds a timer for start-to-close, and on failure or timeout schedules the next
attempt with the retry policy's backoff. Nothing in the activity is recorded except its result, so
side effects inside it (here, the fake PSP map in the JVM) are invisible to the engine; session 5
exploits that.

On the server, Frontend accepts the gRPC calls, History owns each workflow (hashed by workflow ID to
a shard, one owner host per shard) and Matching serves task queues. History writes new events, the
workflow's current state and an internal "transfer task" in one database transaction; a background
processor then pushes that task to Matching, which is the transactional outbox pattern. To build the
same thing from scratch you need: an append-only event table per workflow, a task-queue table or
broker workers poll, a single writer per workflow (a lease or a shard), an outbox from the event log
to the queues, durable timers, and a client library that replays code against the log and turns
blocking calls into commands.

## In production

- Non-deterministic code in a workflow works fine until the first replay, usually the next deploy.
  A logged `Instant.now()` is harmless; `if (Instant.now().getHour() > 17)` sends a replay down the
  other branch (session 4).
- Activity granularity is a design choice. One activity should be one atomic unit of the system it
  calls: a ledger posting with three rows is one activity with one database transaction, not three
  activities that can stop between rows.
- Every activity argument and result is stored in the history. Pass IDs, not documents.

## Interview questions

1. [guide] Where do side effects go in a durable workflow, and why?

   *Answer.* In activities. Workflow code is re-executed on every replay, so a side effect there
   would repeat, and a value read from the world could differ and change the workflow's decisions.
   An activity's result is recorded once and replayed from the history.

2. [design] When would you not use Temporal for a background job?

   *Answer.* A simple fire-and-forget job with no multi-step state (a queue such as SQS is enough),
   or streaming (Kafka). Temporal earns its cost when a process has several steps, waits, retries
   and must survive crashes.

3. [core] What is the object `Workflow.newActivityStub` returns, and what does calling it do?

   *Answer.* A proxy. A call records a request to schedule that activity and blocks until the
   result is in the history.

4. [core] Where do workflow code and activity code run? Does the server run either?

   *Answer.* Both on your workers. The server stores histories and queues tasks and never executes
   your code.

## Lab

With server and worker running, from a third terminal:

```bash
temporal workflow start --type RefundWorkflow \
  --task-queue refund-task-queue --workflow-id refund-s2-1 \
  --input '{"refundId":"r-1","paymentId":"p-1",
            "amountMinor":1999,"currency":"EUR"}'
temporal workflow show --workflow-id refund-s2-1
```

The worker logs `validate`, `reserveFunds`, `submitToPsp`, `postLedger`, `notifyCustomer`; `show`
prints the history and the result. In the Web UI open `refund-s2-1`, tab History, and find the
recorded result of `SubmitToPsp`.

Then predict, and try:

1. Start again with the same workflow ID after the first run finished, and once while a run is
   still going. To keep one going, restart the worker with a slow PSP step:
   `mvn -q spring-boot:run -Dspring-boot.run.arguments=--refund.psp-delay=PT30S`.
2. Start with a new workflow ID but the same `refundId`. What does `submitToPsp` do, and why is
   that not enough protection in production?
3. Stop the worker, start a workflow, look at it in the UI, start the worker again.

## Exercises

1. Merge `validate` and `reserveFunds` into one activity `validateAndReserve`. What do you gain and
   lose? When would you choose each?
2. `postLedger` writes a debit, a credit and a fee row. One activity or three? What does a crash
   between the first and second row mean?

## Answers

Lab: (1) after the first run completed, the same ID started a new run; while a run is open, the
start is refused by default (`--id-reuse-policy` and `--id-conflict-policy` change this). Using the
refund ID as workflow ID gives at most one running refund per ID. (2) It returns the stored PSP
reference without calling again, but only in this JVM; another worker would call the PSP again. A
real PSP must deduplicate on a key it stores. (3) The workflow stays Running with its first task
waiting in the queue, and continues when the worker comes back (session 5).

Exercises:

1. Merging gives one round trip and, if both steps hit the same database, one transaction. That
   closes the race where validation passes and the account changes before the reservation. You
   lose a separate retry policy and timeout per step and a separate entry in the history, and
   every retry re-runs validation. A common middle ground keeps a cheap `validate` for early,
   clear rejections and makes `reserveFunds` guard itself with a conditional update
   (`... WHERE status = 'ACTIVE' AND available >= :amount`). Separate activities make sense when
   validation calls another system (fraud, KYC) or is expensive.
2. One activity, one database transaction: a crash between rows rolls everything back and the retry
   starts clean. Three activities leave an unbalanced ledger visible to readers until the retry, and
   need compensation if the workflow is cancelled in between. Also write an idempotency key (for
   example a unique ledger transaction ID) in the same transaction: if the worker dies after the
   commit but before reporting success, the retry must detect the posting, not post it twice.
