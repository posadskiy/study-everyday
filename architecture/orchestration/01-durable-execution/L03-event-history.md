# Lesson 3 — Event history

The event history is the state of a workflow. This lesson covers what is in it, what is not, and
how to read one during an incident.

## What it is

For every workflow execution, the server keeps an append-only, ordered list of events. It is not a
debug log. The workflow object in a worker's memory is a cache. It can be rebuilt from this list at
any time. When memory and history disagree, history wins.

The history records everything that influenced the workflow's decisions:

- its input;
- every activity result;
- timer firings;
- incoming messages;
- results of child workflows;
- time and random values taken through `Workflow.*`.

Timers, messages and child workflows get their own lessons: 7, 8 and 9.

## How a history grows

Each step leaves three records. An activity call becomes:

- `ActivityTaskScheduled`: the request, with its input;
- `ActivityTaskStarted`: a worker picked it up;
- `ActivityTaskCompleted`: the result.

Between steps, the workflow code itself runs. This also leaves three records:
`WorkflowTaskScheduled`, `WorkflowTaskStarted`, `WorkflowTaskCompleted`. Here is the start of the
refund from lesson 2:

```
 1  WorkflowExecutionStarted   input: the RefundRequest
 2  WorkflowTaskScheduled
 3  WorkflowTaskStarted
 4  WorkflowTaskCompleted      code ran, asked for Validate
 5  ActivityTaskScheduled      Validate, with its input
 6  ActivityTaskStarted
 7  ActivityTaskCompleted      Validate's result
 8  WorkflowTaskScheduled      woken up: a result arrived
 ...                           same pattern for the other steps
    WorkflowExecutionCompleted the RefundResult
```

## Under the hood

A workflow task is one chance for the workflow code to run. The server schedules one whenever
something happens that the workflow may care about: it started, an activity finished, a timer
fired, a message arrived. A worker takes the task and runs the code until it blocks again. Then it
answers with a list of **commands**: "schedule activity SubmitToPsp", "start a timer", "complete
the workflow". The server turns each command into an **event** and appends it. Commands are what
the code asks for. Events are what got recorded. Replay (lesson 4) compares the two.

An event is a protobuf `HistoryEvent`. It has a dense `event_id` (1, 2, 3, ...), a time, a type and
attributes for that type. Events point at each other by ID. `ActivityTaskCompleted` carries the
`scheduled_event_id` of its `ActivityTaskScheduled`. This is how the SDK routes a result to the
call that asked for it. Arguments and results are `Payload`s: bytes plus metadata such as
`encoding: json/plain`. The SDK's data converter turns your objects into payloads (Jackson in
Java). The server never parses them, it only stores bytes. So you can plug a codec into the client
that compresses or encrypts the bytes, and the server keeps working.

On the server, each workflow has two records, written together. The events go into a history table
(`history_node` in the SQL schema), appended in batches. Next to it is **mutable state**: one row
per execution in `executions`, with side tables. It holds the next event ID, pending activities with
their attempt and last failure, pending timers and pending children. Mutable state is why retries
are invisible in the history: they update the pending activity, not the log. Every write is
optimistic. It commits only if two values are still what this host read: the shard's `range_id`,
which grows each time a host takes over the shard, and the execution's version. A host that lost the
shard, or raced another writer, fails to commit. From scratch:

```sql
events(workflow_id, event_id, type, data, PRIMARY KEY (workflow_id, event_id))
-- plus one state row per workflow; every append is one transaction that ends with:
UPDATE state SET next_event_id = :n + :k WHERE id = :id AND next_event_id = :n
-- 0 rows updated: someone else appended first; reload and try again
```

## What is not in the history

- **An attempt that is still running.** `ActivityTaskStarted` is written together with the result,
  when the attempt ends. While a PSP call is in flight, the history ends at
  `ActivityTaskScheduled`. You see the running attempt only as a "pending activity" in
  `temporal workflow describe`.
- **Failed attempts that were retried.** Two failures and a success leave one Scheduled, one
  Started and one Completed. While the activity retries, the attempt count and the last failure
  live in the pending activity. You cannot rebuild the retries from the history. You need logs and
  metrics.
- **The side effect itself.** The history says the PSP returned reference `psp-ab3b`. It never says
  that money moved.
- **Queries.** Read-only questions to a workflow (lesson 8) leave no events.

## In production

- **Size limits.** The documented defaults: a warning at about 10 K events or 10 MB of history, a
  hard stop at about 50 K events or 50 MB, and about 2 MB per payload. A workflow that hits the
  hard limit is terminated. Large payloads also make every replay slower.
- **Privacy.** Inputs and results are stored as readable JSON. They are visible in the Web UI and
  kept for the namespace's retention period. Card data or names in activity arguments end up there.
  Pass IDs, or encrypt payloads with a custom data converter (module 3.2).
- **Payload shape is a contract.** Running workflows keep the old shape of `RefundRequest`.
  Renaming a field breaks them (versioning, module 1.4).
- **Timestamps are a free profiler.** A long gap between `ActivityTaskScheduled` and
  `ActivityTaskStarted` means one of two things. The task waited for a worker. Or a worker died and
  the attempt timed out (lesson 5).

## Interview questions

1. [guide] You design a workflow engine that must survive process restarts. What do you persist,
   and how do you rebuild state?

   *Answer.* Persist an append-only history per workflow: the input, each step's request and
   result, and every external input. Rebuild state by running the deterministic workflow code
   against it again. Serve recorded results instead of calling again. Shard histories by workflow
   ID, so one owner writes each history.

2. [practice] The PSP committed the refund, but Temporal has no completion for the activity. What
   does the history show, and what must the next attempt do?

   *Answer.* It shows `ActivityTaskScheduled` and nothing after it, or a timeout and then a retry.
   The money may have moved anyway. The next attempt must send the same idempotency key: stable for
   the refund, never the attempt number. Then the PSP returns the existing refund instead of
   creating a second one. If the outcome cannot be confirmed, the state is "unknown, reconcile",
   not "failed".

3. [core] What is the difference between a command and an event?

   *Answer.* A command is what workflow code asks for in a workflow task ("schedule activity X").
   An event is what the server records. Commands become events. Replay compares new commands with
   old events.

4. [core] Which of these is in the history: an activity's input, its result, its side effect, a
   failed attempt that was retried, a query?

   *Answer.* The input and the result. Not the side effect, not retried attempts, not queries.

## Lab

```bash
mvn -q test -Dtest=L03EventHistoryTest
```

[`L03EventHistoryTest`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/L03EventHistoryTest.java)
runs
[`ThreeStepWorkflow`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/ThreeStepWorkflow.java)
(validate, reserve, psp). It has two tests:

- `historyStoresEveryInputAndEveryResult` prints the finished history. It reads from it the
  workflow input, every activity input and result, and the workflow result, as stored JSON.
  `run(...)` on a workflow stub blocks until the workflow completes, so the history is full when
  it is read. `WorkflowClient.start(...)`, used in the second test, returns at once.
- `activityThatIsStillRunningIsNotInTheHistoryYet` holds the psp activity open and reads the
  history in the meantime. The history ends at `ActivityTaskScheduled`, with no Started event for
  psp. After psp is released, the Started event appears.

You can see the same thing on the real server during a slow call. Restart the worker with a 60 s
PSP step (`mvn -q spring-boot:run -Dspring-boot.run.arguments=--refund.psp-delay=PT60S`). Start a
refund with a new ID. While it waits, run:

```bash
temporal workflow show --workflow-id refund-s3-1
temporal workflow describe --workflow-id refund-s3-1
```

`show` ends at `ActivityTaskScheduled`. `describe` lists the pending activity with its attempt
number. In the Web UI, find the workflow's input and the duration of `SubmitToPsp`.

## Exercises

1. A refund's history ends with `ActivityTaskScheduled` for `SubmitToPsp`. Nothing was added for
   five minutes. Did the PSP call happen? Is the workflow dead? What do you check first?
2. A colleague wants to add the customer's name and address to `RefundRequest`, "so the
   notification activity has them". Argue against it, and propose the alternative.
3. Predict which new event types appear in the history when a workflow sleeps 5 minutes between two
   activities. (Check in lesson 7.)
4. Run the real-server part of the lab to the end. The PSP step takes 60 s, but
   `startToCloseTimeout` is 30 s. The UI shows a second attempt, yet the refund completes after
   about a minute. Why did it not fail after 5 attempts? Read `submitToPsp` in
   `RefundActivitiesImpl`. What would happen with a real PSP?

## Answers

Exercises:

1. Unknown. A worker may be inside the call, or may have died in it. So the PSP may or may not have
   the request. The workflow is not dead. It waits until the attempt finishes or times out
   (`startToCloseTimeout`), then retries. Check `temporal workflow describe`: the pending activity,
   its attempt number, the last failure, and whether any worker polls the queue.
2. The history would store the personal data in readable form for the whole retention period, and
   show it in the UI. Pass the customer ID. Let the notification activity load the contact details
   itself.
3. `TimerStarted` and `TimerFired`, plus a workflow task after the timer fires.
4. `submitToPsp` uses `computeIfAbsent` on a `ConcurrentHashMap`. A second caller for the same
   key blocks until the first computation ends. Attempt 1 starts at 0 s and sleeps inside it.
   At 30 s it times out, and attempt 2 starts on the same worker at about 30.2 s. Attempt 2 does
   not sleep its own 60 s: it waits for attempt 1's computation. At 60 s it gets the stored
   reference, after about 29.8 s, just under its timeout, so it succeeds. Attempt 1's late result
   is rejected. With a real PSP, each attempt waits its own 60 s, each one times out, and after 5
   attempts the workflow fails. Every timed-out call may still refund at the PSP, so without an
   idempotency key the customer could get up to 5 refunds.
