# Lesson 5 — Workers, task queues and a real crash

Which process does what? How does work reach a worker? What happens when you `kill -9` a worker in
the middle of the PSP call? The crash lab is the centre of the module. Everything from lessons 2–4
shows up in its output.

## Server, worker, client

- The **server** stores histories, holds task queues and runs durable timers. It never runs your
  code.
- A **worker** is your process. It opens long-poll connections to the server and asks for work on
  one or more task queues. Connections go from the worker to the server, never the other way. So
  workers need no inbound ports, and you can add or remove them freely.
- A **client** starts workflows and talks to running ones. This is the `temporal` CLI, or your
  service through the SDK's `WorkflowClient`.

There are two kinds of task. Both go through task queues.

- A **workflow task** says "run this workflow's code until it blocks". The answer is a list of
  commands.
- An **activity task** says "run this activity method". The answer is a result or a failure.

In this project, annotations next to the code set the queue:

```java
@WorkflowImpl(taskQueues = RefundWorkflowImpl.TASK_QUEUE)  // the workflow
@ActivityImpl(taskQueues = RefundWorkflowImpl.TASK_QUEUE)  // the activity bean
```

`application.yaml` tells the Spring Boot starter where to find them:

```yaml
spring.temporal.workers-auto-discovery:
  workflow-packages: [com.posadskiy.orchestration.payment.refund]
  register-activity-beans: true
```

Two traps, both measured here:

- Without `register-activity-beans`, the worker polls only for workflow tasks. Every refund stops
  after its first activity is scheduled.
- Without auto-discovery, the annotations alone start no worker at all. Workflows sit at their
  first workflow task.

## Under the hood

The server is several services. **Frontend** takes the gRPC API calls. **History** owns workflow
state, sharded by workflow ID, and fires timers. **Matching** owns task queues: a broker that pairs
one task with one poller. It matches by queue name only. It does not know which types a worker
registered, so every worker on a queue must register the same types. For each queue it keeps two
waiting lists: pollers, and tasks (a backlog in the database). A new task goes to a waiting poller
if there is one ("sync match"); otherwise it is stored. A new poll takes a stored task if there is
one; otherwise it waits up to about a minute. A sync match skips only the queue's own write. Before
handing a task over, Matching asks History to record the start: attempt, time and worker identity.
So the history is complete either way.

A task queue is split into partitions (4 by default), spread over the Matching hosts, so one busy
queue can use several machines. Locally, `temporal server start-dev` runs all these services in one
process, with one port for clients (7233) and one for the Web UI (8233). There is one Matching, so
it owns all 4 partitions. Adding workers scales the execution of your code. It does not scale
History or its database.

In the Java SDK, `WorkerFactory` creates one `Worker` per task queue. It contains a workflow worker
and an activity worker. Each has poller threads and a fixed number of execution slots
(`maxConcurrentActivityExecutionSize`, 200 by default). A poller asks for a task only when a slot is
free. So a busy worker stops polling, and tasks wait on the server. You see this as
schedule-to-start latency: the time a task waits in the queue before a worker takes it. The worker
itself does not get overloaded. A poll is an ordinary gRPC call that the server holds for up to
about a minute. An empty response just means "poll again".

Sticky execution (lesson 2): after a workflow task, the worker also polls a private queue named
after itself. The name includes a random UUID, and the worker sends it with each completed
workflow task. History stores it in the execution's state and sends that execution's next task
there, with only the new events. A restarted worker gets a new UUID, so it never takes tasks from
its old queue. That is correct: it has no cache. The task
goes to the normal queue instead, with the full history, when:

- it is the first task of a new execution;
- nobody takes it from the sticky queue within 5 s (the default; set it with
  `WorkerOptions.setStickyQueueScheduleToStartTimeout`);
- nobody has polled the sticky queue lately, for example after a crash;
- the worker shut down cleanly and reset its stickiness;
- the previous workflow task failed or timed out.

Any worker takes it and replays the full history. A crash in the middle of an activity is handled
differently. When the attempt started, History stored a timer task: a row with a fire time, here
start + 30 s. When it fires and the attempt is still open, History schedules the retry. From
scratch, a task queue is this query plus a long-poll endpoint:

```sql
SELECT ... FROM tasks WHERE queue = :q ORDER BY id FOR UPDATE SKIP LOCKED LIMIT 1
```

The worker does not delete the task. It sets a deadline on it. If the worker does not report by
then, the task becomes visible again, and another worker takes it.

## The crash lab

[`scripts/crash-lab.sh`](scripts/crash-lab.sh) does this, with real processes:

1. Starts a dev server.
2. Starts worker 1 with `--refund.psp-delay=PT25S`, so `submitToPsp` takes 25 s.
3. Starts a refund.
4. When worker 1 logs `submitToPsp`, kills it with `kill -9`.
5. Starts worker 2 with a 1 s PSP step, and waits until the refund completes.
6. Prints the logs of both workers and the history.

```bash
./architecture/orchestration/01-durable-execution/scripts/crash-lab.sh
```

It takes about 100 s. The first run builds the classpath. Before you run it, write down two
predictions: how often `validate` and `submitToPsp` will run, and how long until the refund
completes.

A real run:

```
--- worker 1 (killed) ---
13:56:44.966  validate refundId=r-1
13:56:44.986  reserveFunds refundId=r-1
13:56:44.996  submitToPsp refundId=r-1
--- worker 2 ---
13:57:16.036  submitToPsp refundId=r-1
13:57:17.189  postLedger refundId=r-1
13:57:17.197  notifyCustomer refundId=r-1

 17  13:56:44  ActivityTaskScheduled   SubmitToPsp
 18  13:57:15  ActivityTaskStarted     worker 2's attempt
 19  13:57:17  ActivityTaskCompleted
 ...
 35  13:57:17  WorkflowExecutionCompleted
```

What it shows:

- `validate` and `reserveFunds` ran once. Worker 2 replayed the workflow code, and their results
  came from the history.
- `submitToPsp` ran twice. The first attempt died inside the call. The server retried it on worker
  2. The fake PSP is a map in each JVM, so worker 2 knew nothing about the first attempt. A real PSP
  may already have paid. Only an idempotency key that the PSP stores prevents a double refund
  (lesson 6).
- Recovery took 31 s. This is the activity's `startToCloseTimeout` of 30 s. The server cannot tell
  a slow worker from a dead one. So it waits for the attempt to time out, then schedules the next
  one. After a crash in the middle of an activity, your recovery time is your timeout. Heartbeats
  make it shorter (lesson 6).
- The crash left no event of its own. The history looks like a normal run with a 31 s gap between
  events 17 and 18. The killed attempt was never written.
- Nobody ran recovery code. Worker 2 just started polling. The workflow was never "failed".

## In production

- **Workers are disposable.** State lives in the server. This makes rolling deploys and spot
  instances safe. It is also why activities must not depend on state in the worker process.
- **A deploy delays workflows. It does not fail them.** During deploys, watch schedule-to-start
  latency and workflow task latency.
- **Separate task queues** isolate workloads. Put refunds on one queue. Put slow or rate-limited
  work (an LLM call, a fragile PSP) on another queue, with its own workers. A flood on one cannot
  starve the other. You can also rate-limit a queue
  (`WorkerOptions.setMaxTaskQueueActivitiesPerSecond`).
- **Worker cache size** (`WorkerFactoryOptions.setWorkflowCacheSize`) limits memory. Evicted
  executions are replayed on their next task. So determinism must hold all the time, not only after
  crashes.
- **Wrong registration looks like a hang, not an error.** Workflows stay Running with a task that
  nobody polls. Check the queue's pollers in the Web UI, or with `temporal task-queue describe`.

## Interview questions

1. [practice] A worker loses its in-memory state after an activity completed. How does another
   worker continue without charging the customer again? (Same question as lesson 4. Here, explain
   it with the crash lab.)

   *Answer.* The server gives the next workflow task to another worker, with the full history. That
   worker replays the workflow code. The results of completed activities come from the history, so
   the charge is not repeated. Only an activity that was in flight runs again. This is why it needs
   an idempotency key.

2. [design] Your Temporal cluster is slow. Will adding workers help?

   *Answer.* Only if the bottleneck is running your code: high schedule-to-start latency, busy
   workers. If the History service or the database is saturated, more workers add load, not
   throughput.

3. [guide] How do task queues and workers scale, and how would you isolate a slow dependency?

   *Answer.* To scale, add worker processes that poll the same queue. No code changes. Put a slow or
   rate-limited dependency on its own task queue, with its own workers and rate limit. Then its
   backlog does not delay other work.

4. [core] What happens to a started workflow when no worker polls its queue?

   *Answer.* It stays Running. Its first workflow task waits in the queue. It continues when a
   worker starts polling. Nothing is lost.

5. [core] Why does a worker crash in the middle of an activity cost about one start-to-close
   timeout?

   *Answer.* The server cannot tell a dead worker from a slow one. Without heartbeats, it learns
   about the loss only when the attempt's start-to-close timeout expires. Then it schedules a
   retry.

## Lab

Part A, no server:

```bash
mvn -q test -Dtest=L05TasksWaitForWorkersTest
```

[`L05TasksWaitForWorkersTest`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/L05TasksWaitForWorkersTest.java)
starts a workflow before any worker polls. The history has two events,
`WorkflowExecutionStarted` and `WorkflowTaskScheduled`. No activity has run. Then the worker starts,
and the workflow completes normally.

Part B, with a real server: run `scripts/crash-lab.sh`, as in "The crash lab" section above. Then
two follow-ups:

1. Set `startToCloseTimeout` in `RefundWorkflowImpl` to 10 s and run again. The PSP delay is 25 s.
   So the attempt now times out even without a crash, and the PSP is called again. What does this
   tell you about choosing a timeout?
2. Do all activities of one refund run on the same worker? This one runs without the script, and
   nothing is killed. You need four terminals: the server, two workers and the client.

   Terminal 1, the dev server: `temporal server start-dev`.

   Terminals 2 and 3, one worker each, from `payment-disputes` (start the second once the first is
   up, so the two builds do not overlap):

   ```bash
   mvn -q spring-boot:run -Dspring-boot.run.arguments="--server.port=0 --refund.psp-delay=PT1S"
   ```

   Terminal 4, the client, starts ten refunds:

   ```bash
   for i in $(seq 1 10); do
     temporal workflow start --type RefundWorkflow --task-queue refund-task-queue \
       --workflow-id "refund-two-workers-$i" \
       --input "{\"refundId\":\"r-$i\",\"paymentId\":\"p-$i\",\"amountMinor\":1999,\"currency\":\"EUR\"}"
   done
   ```

   Each activity logs its `refundId`. Pick one, say `r-3`, and look for it in terminals 2 and 3.

## Exercises

1. Move `notifyCustomer` to its own task queue, served by a second worker. Make that worker slow.
   What happens to the PSP and ledger steps of other refunds? (Set the queue with
   `ActivityOptions.setTaskQueue`.) To make the worker slow, do two things. First, sleep in
   `notifyCustomer`, as `submitToPsp` does with `refund.psp-delay`; keep it under the 30 s
   `startToCloseTimeout`, say 10 s. Second, give that worker one activity slot
   (`maxConcurrentActivityExecutionSize = 1`). With the default 200 slots, ten slow notifications
   run in parallel and nothing waits.
2. Change the crash: worker 1 dies after `postLedger` wrote the ledger entry, before it reported
   the result. Without running it, predict: which activities run on worker 2, how many ledger
   entries a real ledger ends up with, and how long the refund takes. What does worker 2 do during
   replay?

## Answers

Lab:

1. Every attempt longer than the timeout is cut off and retried. The old call may still complete at
   the PSP. So a timeout that is too small causes duplicate calls without any crash. Set it above
   the real worst-case duration.
2. No. Each activity task goes to whichever worker polls first.

Exercises:

1. The PSP and ledger steps of other refunds stay fast. They are on a different queue, served by
   different workers. Only notifications queue up: with one slot and 10 s each, the tenth waits
   about 90 s. Its refund completes that late, but its money moved on time.
2. Worker 2 replays: `validate`, `reserveFunds` and `submitToPsp` return their results from the
   history and do not run. `postLedger` is scheduled but has no result, so the code waits for it.
   After about 30 s (`startToCloseTimeout`) the server retries it on worker 2, then
   `notifyCustomer` runs live. `postLedger` ran twice. The fake ledger is a map in each JVM, so it
   shows one entry, but a real ledger has two unless `postLedger` is idempotent (lesson 6).
