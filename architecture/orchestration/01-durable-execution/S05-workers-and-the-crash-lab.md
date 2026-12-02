# Session 5 — Workers, task queues and a real crash

Which process does what, how work reaches a worker, and what happens when you `kill -9` a worker in
the middle of the PSP call. The crash lab is the centre of the module: everything in sessions 2–4
shows up in its output.

## Server, worker, client

The **server** stores histories, holds task queues and runs durable timers. It never runs your
code. A **worker** is your process: it opens long-poll connections to the server and asks for work
on one or more task queues. Connections go from worker to server, never the other way, so workers
need no inbound ports and can be added or removed freely. A **client** starts workflows and talks
to running ones: the `temporal` CLI, or your service through the SDK's `WorkflowClient`.

There are two kinds of task. A **workflow task** says "run this workflow's code until it blocks"
and is answered with commands. An **activity task** says "run this activity method" and is
answered with a result or a failure. Both go through task queues.

In this project the queue is set by annotations next to the code:

```java
@WorkflowImpl(taskQueues = RefundWorkflowImpl.TASK_QUEUE)  // the workflow
@ActivityImpl(taskQueues = RefundWorkflowImpl.TASK_QUEUE)  // the activity bean
```

and `application.yaml` tells the Spring Boot starter where to find them:

```yaml
spring.temporal.workers-auto-discovery:
  workflow-packages: [com.posadskiy.orchestration.payment.refund]
  register-activity-beans: true
```

Two traps measured here: without `register-activity-beans` the worker polls only for workflow
tasks, so every refund stops after its first activity is scheduled. Without auto-discovery the
annotations alone start no worker at all, and workflows sit at their first workflow task.

## Under the hood

The server is several services. **Frontend** takes the gRPC API calls. **History** owns workflow
state, sharded by workflow ID, and fires timers. **Matching** owns task queues. A task queue is
split into partitions (4 by default) owned by different Matching hosts. When a task arrives and a
poller is already waiting, Matching hands it over in memory ("sync match") and nothing is written;
otherwise the task is persisted and served from the backlog later. Adding workers scales the
execution of your code, not History or its database.

In the Java SDK, `WorkerFactory` creates one `Worker` per task queue, which contains a workflow
worker and an activity worker. Each has poller threads and a fixed number of execution slots
(`maxConcurrentActivityExecutionSize`, 200 by default). A poller asks for a task only when a slot
is free, so a busy worker stops polling and the backlog shows up as schedule-to-start latency on
the server, not as an overloaded process. A long poll is an ordinary gRPC call that the server holds
for up to about a minute; an empty response just means "poll again".

Sticky execution: after a workflow task, the worker polls a private queue named after itself, and
History sends that execution's next task there with only the new events. The task has a
schedule-to-start timeout on the sticky queue (5 s by default, according to the docs; not measured
here); when it expires, History moves the task to the normal queue and any worker replays the full
history. A crash mid-activity is handled by a different timer: when the attempt started, History
created a timer task for its start-to-close timeout, and when that fires with the attempt still
open, it schedules the retry. From scratch, a task queue is
`SELECT ... FROM tasks WHERE queue = :q ORDER BY id FOR UPDATE SKIP LOCKED LIMIT 1`, with a
visibility deadline instead of a delete, held open by a long-poll endpoint.

## The crash lab

[`scripts/crash-lab.sh`](scripts/crash-lab.sh) does this, with real processes:

1. Starts a dev server.
2. Starts worker 1 with `--refund.psp-delay=PT25S`, so `submitToPsp` takes 25 s.
3. Starts a refund.
4. When worker 1 logs `submitToPsp`, kills it with `kill -9`.
5. Starts worker 2 with a 1 s PSP step and waits until the refund completes.
6. Prints both workers' logs and the history.

```bash
./architecture/orchestration/01-durable-execution/scripts/crash-lab.sh
```

It takes about 100 s (the first run builds the classpath). Before running, write down: how often
`validate` and `submitToPsp` will run, and how long until the refund completes.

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
- `submitToPsp` ran twice. The first attempt died inside the call; the server retried it on worker
  2. The fake PSP is a map in each JVM, so worker 2 knew nothing about the first attempt. A real PSP
  may already have paid. Only an idempotency key the PSP stores prevents a double refund (session 6).
- Recovery took 31 s, which is the activity's `startToCloseTimeout` of 30 s. The server cannot tell
  a slow worker from a dead one, so it waits for the attempt to time out, then schedules the next
  one. Recovery time after a crash mid-activity is your timeout. Heartbeats shorten it (session 6).
- The crash left no event of its own: the history looks like a normal run with a 31 s gap between
  events 17 and 18. The killed attempt was never written.
- Nobody ran recovery code. Worker 2 just started polling, and the workflow was never "failed".

## In production

- **Workers are disposable**; state lives in the server. That is what makes rolling deploys and spot
  instances safe, and why activities must not depend on state in the worker process.
- **A deploy delays workflows, it does not fail them.** Watch schedule-to-start latency and
  workflow task latency during deploys.
- **Separate task queues** isolate workloads: refunds on one queue, slow or rate-limited work (an LLM
  call, a fragile PSP) on another with its own workers. A flood on one cannot starve the other. A
  queue can also be rate-limited (`WorkerOptions.setMaxTaskQueueActivitiesPerSecond`).
- **Worker cache size** (`WorkerFactoryOptions.setWorkflowCacheSize`) bounds memory. Evicted
  executions are replayed on their next task, so determinism has to hold all the time, not just
  after crashes.
- **Misconfigured registration** looks like a hang, not an error: workflows stay Running with a task
  nobody polls. Check the queue's pollers in the Web UI or with `temporal task-queue describe`.

## Interview questions

1. [practice] A worker loses its in-memory state after an activity completed. How does another
   worker continue without charging the customer again? (Same question as session 4; here, explain
   it with the crash lab.)

   *Answer.* The server gives the next workflow task to another worker with the full history. That
   worker replays the workflow code; completed activity results come from the history, so the
   charge is not repeated. Only an activity that was in flight runs again, which is why it needs an
   idempotency key.

2. [design] Your Temporal cluster is slow. Will adding workers help?

   *Answer.* Only if the bottleneck is executing your code (high schedule-to-start latency, busy
   workers). If the History service or the database is saturated, more workers add load, not
   throughput.

3. [guide] How do task queues and workers scale, and how would you isolate a slow dependency?

   *Answer.* Add worker processes polling the same queue to scale, without code changes. Isolate a
   slow or rate-limited dependency on its own task queue with its own workers and rate limit, so
   its backlog does not delay other work.

4. [core] What happens to a started workflow when no worker polls its queue?

   *Answer.* It stays Running with its first workflow task waiting in the queue, and proceeds when
   a worker starts polling. Nothing is lost.

5. [core] Why does a worker crash in the middle of an activity cost about one start-to-close timeout?

   *Answer.* The server cannot tell a dead worker from a slow one. Without heartbeats it learns
   about the loss only when the attempt's start-to-close timeout expires, and then schedules a
   retry.

## Lab

Part A, no server:

```bash
mvn -q test -Dtest=S05TasksWaitForWorkersTest
```

[`S05TasksWaitForWorkersTest`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/S05TasksWaitForWorkersTest.java)
starts a workflow before any worker polls. The history has two events, `WorkflowExecutionStarted`
and `WorkflowTaskScheduled`, and no activity has run. Then the worker starts and the workflow
completes normally.

Part B is the crash lab above. Then change it:

1. Set `startToCloseTimeout` in `RefundWorkflowImpl` to 10 s and rerun. The PSP delay is 25 s, so
   the attempt now times out even without a crash, and the PSP is called again. What does that tell
   you about choosing a timeout?
2. Run two workers without killing anything and start ten refunds. Do all activities of one refund
   run on the same worker?

## Exercises

1. Move `notifyCustomer` to its own task queue served by a second worker, and make that worker
   slow. What happens to the PSP and ledger steps of other refunds? (Set the queue with
   `ActivityOptions.setTaskQueue`.)
2. Draw the crash lab as a sequence diagram (client, server, worker 1, worker 2) with events 14–19
   on it, and narrate what worker 2 does during replay.

## Answers

Lab: (1) every attempt longer than the timeout is cut off and retried while the old call may still
complete at the PSP, so a too-small timeout causes duplicate calls without any crash; set it above
the real worst-case duration. (2) No. Each activity task goes to whichever worker polls first.

Exercises: (1) Other refunds' PSP and ledger steps stay fast: they are on a different queue served
by different workers. Only notifications queue up. (2) Worker 2's replay: validate and reserve
served from history, `submitToPsp` already scheduled, so the code waits; after the retry's result
(event 19) the workflow continues live.
