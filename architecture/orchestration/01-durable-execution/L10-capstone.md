# Lesson 10 — Capstone

Build one feature into the real refund workflow with what you know. Then answer the final questions
without notes.

## Part 1: build

Starting point:
[`RefundWorkflow`](../payment-disputes/src/main/java/com/posadskiy/orchestration/payment/refund/RefundWorkflow.java),
validate → reserve → PSP → ledger → notify.

Requirements:

1. A query `getStage()`. It returns `STARTED`, `VALIDATED`, `RESERVED`, `PSP_SUBMITTED`,
   `LEDGER_POSTED`, `COMPLETED` or `CANCELLED`, updated as each step completes.
2. A signal `cancel(String reason)`.
   - If it arrives before the PSP step starts, the refund stops. The remaining steps are skipped.
     The stage and the result status become `CANCELLED` (add it to `RefundResult.RefundStatus`).
   - If it arrives after the PSP step started, it is recorded and ignored. Money may have moved, and
     undoing it is the saga problem of module 1.3.
   - Write in a comment why the cut-off is the PSP call.
3. Check for cancellation between steps, in workflow code, with a plain field. Do not change the
   activities. Keep the existing test green.

To make "cancel before the PSP" testable, you need a deterministic point where a signal can win.
The simplest: `Workflow.await(Duration.ofSeconds(5), () -> cancelRequested)` before the PSP call.
Decide whether you would ship this: every refund now takes at least 5 s. (A cooling-off window is a
real product feature in some payment flows.)

Tests to write, each with a one-line comment that says what it proves:

- `stageAdvancesThroughTheSteps`: after completion, `getStage()` is `COMPLETED`. A query on a closed
  workflow works.
- `cancelBeforePspStopsTheRefund`: the PSP activity was never called. The result and the stage are
  `CANCELLED`.
- `cancelAfterPspIsIgnored`: send the signal from inside the PSP activity. PSP and ledger ran, the
  result is `COMPLETED`, and the history still has the `WorkflowExecutionSignaled` event.
- `queryLeavesNoTrace`: two `getStage()` calls do not change the history length.
- `replayStillWorks`: record a history, and replay it with `WorkflowReplayer` against your code.
- `breakingChangeIsDetected`: swap validate and reserve in a copy of the class. Replaying the old
  history fails with a non-determinism error.

The answer key is
[`L10CapstoneReferenceTest`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/L10CapstoneReferenceTest.java).
It has a test-scope copy of the workflow and the first five tests. It returns the status as a
`String` instead of `RefundResult`. Open it after your version is green, or after 30 minutes
stuck. Compare the design choices: where the cut-off is, the cost of the window, what `getStage()`
returns during the window.

## Part 2: the crash, on paper

A refund runs. The worker is killed inside `submitToPsp`. A new worker finishes the refund.

1. Write the history up to the crash. Mark the last event written before it.
2. Narrate what the new worker does, line by line through `process()`: served from history, or
   live?
3. Which activities ran once? Which ran twice? Which code ran again that is not an activity?
4. How long does recovery take? Which setting controls it? How would you shorten it?
5. What makes the repeated PSP call harmless?

## Part 3: twice versus same every time

1. List what may run more than once, and why each can repeat.
2. List what must come out the same on every run.
3. Fine or broken, and the fix:

   ```java
   if (request.amountMinor() > 100_000) activities.review(request);
   String id = UUID.randomUUID().toString();
   new Thread(() -> activities.notifyCustomer(r, ref)).start();
   Workflow.sleep(Duration.ofDays(30));
   for (var m : new HashSet<>(merchantIds)) activities.settle(m);
   ```

## Part 4: choose the message

Signal, query or update? Give two reasons for each: is it recorded, and does the caller need an
answer?

- The customer adds evidence.
- Dispute status on a dashboard.
- A reviewer approves, and the UI shows the new state.
- A PSP webhook: "refund settled".
- Support asks: "has the customer been notified yet?".

## Part 5: answer aloud, about a minute each

These are the questions from lessons 1–9 that interview sources actually list, plus the core ones
that any workflow-engine interview reaches. Answer before you read the short answer.

1. [practice] A worker crashed in the middle of a payment step. What happens?

   *Answer.* Nothing, until the attempt's start-to-close timeout (or heartbeat timeout) expires.
   Then the server retries the activity on any worker. That worker replays the workflow code.
   Finished steps come from the history and are not repeated. The step in flight runs again, so it
   must be idempotent.

2. [practice] How do you prevent a double refund when the PSP's response was lost?

   *Answer.* Send an idempotency key per refund (the refund ID) on every attempt. The PSP stores it
   and returns the existing refund on a repeat. If the outcome still cannot be confirmed, mark it
   unknown and reconcile. Never mark it "not paid".

3. [guide] Why can't workflow code call an HTTP API or read the clock?

   *Answer.* Workflow code runs again on every replay. The call would repeat. A different answer or
   time would send the code down another branch, so its commands no longer match the history. Use
   an activity or `Workflow.currentTimeMillis()`. They record the value.

4. [practice] Is adding a one-second timer before an existing step a safe deploy?

   *Answer.* No. Executions that already passed that point have the step's event where the new code
   issues a start-timer command. This is a non-determinism error. Guard it with
   `Workflow.getVersion`.

5. [guide] How do you design a workflow engine that survives restarts?

   *Answer.* An append-only event history per workflow, sharded by workflow ID. Deterministic
   workflow code, rebuilt by replaying the history. Side effects in idempotent activities, whose
   results are recorded once.

6. [core] Signal or update: when?

   *Answer.* A signal when the sender needs no answer: one-way, recorded, returns once accepted. An
   update when the sender needs the result and a confirmed state change. Its validator rejects bad
   requests before anything is recorded.

7. [core] How would you wait 30 days for a customer reply?

   *Answer.* `Workflow.await(Duration.ofDays(30), () -> replied)`, with the reply arriving as a
   signal. The server owns the timer, and no thread is held. Define what happens when the deadline
   wins.

8. [core] What is the difference between a child workflow and an activity?

   *Answer.* An activity is one action with a side effect and a result. A child workflow is a full
   workflow with its own ID, history, waits and messages. Its close policy ties its lifecycle to
   the parent.

9. [design] When would you not use Temporal?

   *Answer.* For a simple one-step background job: a queue is enough. For streaming: Kafka. Or when
   the interview round asks you to design the orchestration yourself.

## Answers

Part 2:

1. The started event, then a workflow task, validate's three events, a workflow task, reserve's
   three events, a workflow task, and `ActivityTaskScheduled` for `SubmitToPsp` as the last event.
   The attempt in flight is not in the history.
2. `process()` runs from the top. `validate` and `reserveFunds` return their results from the
   history. `submitToPsp` is already scheduled, so the code waits. When the retry's result is
   recorded, the code continues live: ledger, notify, return.
3. Validate and reserve ran once. `submitToPsp` ran twice: the killed attempt and the retry. The
   workflow code ran again, during replay.
4. About one start-to-close timeout: 31 s in the crash lab, with a 30 s timeout. Shorten it with a
   heartbeat and a short heartbeat timeout, or with a smaller start-to-close if the call allows it.
5. An idempotency key per refund (the refund ID) that the PSP stores. The retry then returns the
   existing refund.

Part 3:

1. Activities: retries, timeouts, crash recovery. The external call inside an activity. Workflow
   code: every replay. Signal and update handlers: every replay.
2. The workflow's control flow, and the order and type of its commands. Values from
   `Workflow.currentTimeMillis()` and `Workflow.randomUUID()`. The iteration order of collections
   that drive commands.
3. Line by line:
   - The `if` on the amount: fine.
   - `UUID.randomUUID()`: broken. Use `Workflow.randomUUID()`.
   - `new Thread`: broken. Use `Async.function`.
   - `Workflow.sleep`: fine.
   - The `HashSet` loop: broken. Iterate a sorted collection.

Part 4:

- Evidence: signal. Recorded, one-way.
- Dashboard: query. Not recorded, read-only.
- Approval: update. Recorded, returns the new state, can validate.
- Webhook: signal. Recorded, idempotent on the refund ID.
- Support question: query.

## Under the hood

The whole module as one design you could build.

**Storage.** An append-only `events` table per workflow, and a mutable-state row with a version.
Both are written in one transaction, with conditional updates. The `tasks` and `timers` tables are
written in the same transaction (the outbox). So an appended event can never lose its follow-up
task. **Ownership:** workflows are hashed to shards, one host owns a shard at a time, and every
write carries a fencing token.

**Server loops.**

- A transfer processor that moves tasks from the outbox into task queues.
- A timer processor that fires due timers and timeouts, and appends their events.
- Long-poll endpoints for workflow tasks and activity tasks.
- An inbox for signals and updates, drained into the next workflow task.
- Retry logic that updates the pending activity instead of the log.

**Client library.**

- A deterministic scheduler for workflow code that runs one thread at a time.
- A cursor that replays events and compares each command the code emits with the next recorded
  event.
- Recorded time, randomness and version markers.
- An activity runner that reports results with a task token, so the late results of old attempts
  are rejected.

The capstone's features map onto it directly. `getStage()` reads a field from the cached state.
`cancel` is an event in the log. The 5 s window is a timer task on the shard.

## Done when

The capstone tests pass, and you can do parts 2–5 without notes. Then move on to
[module 1.2, failure semantics](../README.md#12-failure-semantics--12-h).
