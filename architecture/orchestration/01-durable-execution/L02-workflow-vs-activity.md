# Lesson 2 — Workflow vs activity

Temporal splits your program into two kinds of code. The two kinds have opposite rules. This lesson
explains why the split exists. It uses the real `RefundWorkflow` from this repository and runs it on
a real server.

## Setup

```bash
# terminal 1: the server (Web UI on http://localhost:8233)
temporal server start-dev

# terminal 2: your worker
cd architecture/orchestration/payment-disputes
mvn -q spring-boot:run
```

The dev server keeps its state in memory. When you stop it, it forgets everything. For labs this
is fine.

Five words you need now. Later lessons go deeper.

- **Server** (terminal 1) stores the state of every workflow and hands out work. It never runs your
  code.
- **Worker** (terminal 2) is your process. It connects to the server, asks for work, runs your code
  and reports results.
- **Task queue** is a named list of work on the server. Workers poll it. Ours is
  `refund-task-queue`.
- **Event history** is the server's append-only log of one workflow execution (lesson 3).
- **Workflow ID** names an execution, for example `refund-s2-1`. Each start under an ID is a run.
  Each run has its own run ID.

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

It reads like the naive refund from lesson 1. This is the point. The code stays ordinary, and the
engine makes it survive crashes.

`activities` is not your implementation. It is a proxy. `activities.validate(request)` does not run
`validate`. It tells the SDK: "schedule activity Validate with this argument". The server puts this
on a task queue. Some worker runs the real method, and the result comes back. The workflow code
only looks like it made a method call.

`ActivityOptions` is the contract for how the engine handles each call. One attempt may take 30 s.
There are at most 5 attempts. Between them, the engine waits 200, 400, 800 and 1600 ms. The engine
does the retrying, not a loop in your code. Lesson 6 covers how to choose these numbers.

## Why there are two kinds of code

After a crash, the engine must rebuild the workflow's state in memory, on another machine. It does
not take snapshots of memory. It runs your workflow code again from the start, and gives every
call the result that was recorded the first time. This works only if the workflow code is a pure
function of its input and these recorded results. So the program is split in two:

- **Workflow code** makes decisions: the order of steps, branches, waiting. It may run many times,
  once per replay. So it must be **deterministic**: same input and same recorded results give the
  same behaviour. No I/O, no clock, no random, no threads. The only exception is the `Workflow.*`
  APIs, which record the value.
- **Activity code** touches the world: HTTP calls, database writes, e-mails. Its result is recorded
  once and replayed later. An activity can run more than once, because of retries and crashes. So
  it must be **idempotent**: running it twice has the same effect as running it once.

Workflow deterministic, activity idempotent. Nearly every bug in this module breaks one of the two.

A quick test for any line of workflow code: if it ran twice, an hour apart, could the answer differ,
or could a second effect happen? `Instant.now()`, `UUID.randomUUID()`, a REST call, reading a
feature flag: yes. So they go into an activity, or into a `Workflow.*` equivalent
(`Workflow.currentTimeMillis()`, `Workflow.randomUUID()`). `if (amount > 10_000)`: no. It belongs
in the workflow.

## Under the hood

A worker is a gRPC client with two loops. One loop long-polls the server for workflow tasks
(`PollWorkflowTaskQueue`). The other long-polls for activity tasks (`PollActivityTaskQueue`). A poll
waits up to a minute until work arrives. A workflow task carries the workflow's event history.

Why two kinds of task, and not one workflow task that also runs its activities? A workflow task is
a short decision step: it runs in milliseconds and only returns commands. An activity can take
minutes. If the workflow task ran it inline, the workflow could not react to timers or signals
during the call, and the server could not give that call its own timeout, retries and heartbeat.
As separate tasks, activities run in parallel on many workers, and they can run on other machines:
another task queue, another language, a host with the PSP credentials. An activity worker needs no
workflow code, only the activity name and arguments. One process can still poll both, as in this
repository.

The Java SDK runs your workflow method on its own thread, under a deterministic scheduler. Only one
workflow thread runs at a time. A call like `activities.submitToPsp(...)` does not run anything. It
records a `ScheduleActivityTask` command and parks the thread on a promise. When every thread is
parked, the SDK sends the commands back (`RespondWorkflowTaskCompleted`). It keeps the parked state
in a cache. The next task for this workflow goes to this worker's "sticky" queue and carries only
the new events, not the whole history.

An activity task is a plain RPC, turned around. The worker gets the activity name and the
serialized arguments. It calls your Spring bean (`RefundActivitiesImpl`) with ordinary Java. Then it
reports `RespondActivityTaskCompleted` or `Failed`. Timeouts and retries live on the server, not in
the worker. The server holds a timer for start-to-close. On a failure or a timeout, it schedules the
next attempt with the backoff from the retry policy. The engine records only the activity's result.
Side effects inside the activity are invisible to it, like the fake PSP map in the JVM here. Lesson
5 uses this weakness.

On the server, Frontend accepts the gRPC calls. History owns each workflow: the workflow ID is
hashed to a shard, and one host owns each shard. Matching serves the task queues. History writes the
new events, the workflow's current state and an internal "transfer task" in one database
transaction. Then a background processor pushes this task to Matching. This is the transactional
outbox pattern. To build the same thing from scratch, you need:

- an append-only event table per workflow;
- a task-queue table or a broker, which workers poll;
- a single writer per workflow (a lease or a shard);
- an outbox from the event log to the queues;
- durable timers;
- a client library that replays code against the log and turns blocking calls into commands.

## In production

- Non-deterministic code in a workflow works fine until the first replay. Usually this is the next
  deploy. A logged `Instant.now()` is harmless. `if (Instant.now().getHour() > 17)` sends a replay
  down the other branch (lesson 4).
- Activity size is a design choice. One activity should be one atomic unit of the system it calls.
  A ledger posting with three rows is one activity with one database transaction. It is not three
  activities that can stop between rows.
- Every activity argument and result is stored in the history. Pass IDs, not documents.

## Interview questions

1. [guide] Where do side effects go in a durable workflow, and why?

   *Answer.* In activities. Workflow code runs again on every replay. A side effect there would
   repeat. A value read from the world could differ and change the workflow's decisions. An
   activity's result is recorded once and replayed from the history.

2. [design] When would you not use Temporal for a background job?

   *Answer.* For a simple fire-and-forget job with no multi-step state: a queue like SQS is enough.
   For streaming: use Kafka. Temporal is worth its cost when a process has several steps, waits and
   retries, and must survive crashes.

3. [core] What is the object `Workflow.newActivityStub` returns, and what does calling it do?

   *Answer.* A proxy. A call records a request to schedule that activity. Then it blocks until the
   result is in the history.

4. [core] Where do workflow code and activity code run? Does the server run either?

   *Answer.* Both run on your workers. The server stores histories and queues tasks. It never runs
   your code.

## Lab

With the server and the worker running, use a third terminal:

```bash
temporal workflow start --type RefundWorkflow \
  --task-queue refund-task-queue --workflow-id refund-s2-1 \
  --input '{"refundId":"r-1","paymentId":"p-1",
            "amountMinor":1999,"currency":"EUR"}'
temporal workflow show --workflow-id refund-s2-1
```

The worker logs `validate`, `reserveFunds`, `submitToPsp`, `postLedger` and `notifyCustomer`.
`show` prints the history and the result. In the Web UI, open `refund-s2-1`, tab History. Find the
recorded result of `SubmitToPsp`.

Then predict, and try:

1. Start again with the same workflow ID. Do it once after the first run finished, and once while a
   run is still going. To keep a run going, restart the worker with a slow PSP step:
   `mvn -q spring-boot:run -Dspring-boot.run.arguments=--refund.psp-delay=PT30S`.
2. Start with a new workflow ID, but the same `refundId`. What does `submitToPsp` do? Why is this
   not enough protection in production?
3. Stop the worker. Start a workflow and look at it in the UI. Start the worker again.

## Exercises

1. Merge `validate` and `reserveFunds` into one activity, `validateAndReserve`. What do you gain?
   What do you lose? When would you choose each?
2. `postLedger` writes a debit, a credit and a fee row. One activity or three? What does a crash
   between the first and the second row mean?

## Answers

Lab:

1. After the first run completed, the same ID started a new run. While a run is open, the start is
   refused by default. `--id-reuse-policy` and `--id-conflict-policy` change this. With the refund
   ID as the workflow ID, at most one refund per ID runs at a time.
2. It returns the stored PSP reference and does not call again. But only in this JVM: another worker
   would call the PSP again. A real PSP must deduplicate on a key it stores.
3. The workflow stays Running. Its first task waits in the queue. It continues when the worker comes
   back (lesson 5).

Exercises:

1. Merging gives one round trip. If both steps use the same database, it also gives one
   transaction. This closes a race: validation passes, then the account changes before the
   reservation. You lose a separate retry policy and timeout per step, and a separate entry in the
   history. Also, every retry runs validation again. A common middle ground: keep a cheap `validate`
   for early, clear rejections, and make `reserveFunds` guard itself with a conditional update
   (`... WHERE status = 'ACTIVE' AND available >= :amount`). Separate activities make sense when
   validation calls another system (fraud, KYC) or is expensive.
2. One activity, one database transaction. A crash between rows rolls everything back, and the
   retry starts clean. With three activities, readers see an unbalanced ledger until the retry. You
   also need compensation if the workflow is cancelled in between. Also write an idempotency key in
   the same transaction, for example a unique ledger transaction ID. If the worker dies after the
   commit but before it reports success, the retry must detect the posting, not post it twice.
