# Lesson 8 — Signals, queries, updates

A dispute workflow runs for up to 30 days. In the meantime, the outside world wants three things:

- tell it something: "evidence uploaded";
- ask it something: "what stage?";
- ask it to do something and answer: "approve; did it work, and what is the state now?".

Temporal has one message type for each.

## The three

A **signal** is a one-way message that changes state. The client call returns when the server has
accepted and recorded it (`WorkflowExecutionSignaled`), not when the workflow has handled it. There
is no return value.

A **query** is a read-only question. A worker runs the query handler against the workflow's
current state and returns the answer. Nothing is recorded.

An **update** is a request that changes state and returns a result. The caller blocks until the
handler finishes. It can have a validator, which rejects the request before anything is recorded.
Accepted updates are recorded (`WorkflowExecutionUpdateAccepted` and `...UpdateCompleted`).

To choose, ask two questions. Does the caller need an answer? Must the message change state?

- No answer, a state change: signal.
- An answer, no change: query.
- An answer and a change: update.

```java
@WorkflowInterface
public interface ReviewWorkflow {
    @WorkflowMethod  String run(String caseId);
    @SignalMethod    void addEvidence(String note);
    @QueryMethod     String stage();
    @UpdateMethod    String approve(String reviewer);
    @UpdateValidatorMethod(updateName = "approve")
    void validateApprove(String reviewer);
}
```

## Under the hood

All handlers run on the workflow thread, under the same determinism rules as the workflow code.

**Signals.** `SignalWorkflowExecution` goes to History. History appends `WorkflowExecutionSignaled`,
and schedules a workflow task if none is pending. Say a workflow task is running on a worker at
that moment. Then the signal is buffered and written when that task completes, and a new task
follows right away. Each signal call carries a request ID, and History keeps recent IDs in mutable
state. So when the SDK retries one call, the server does not deliver the signal twice. A new call
from your code gets a new ID, so your handler still has to tolerate duplicates. On replay, a signal
is delivered at its position in the history. So state built from signals is rebuilt exactly.
Signalling a workflow that does not exist or is closed fails. Signal-with-start sends a signal and
starts the workflow first if it does not exist yet. History does both in one transaction, so two
callers cannot create two workflows.

**Queries.** A query goes to Matching. Matching routes it to the sticky queue of the worker that
has the execution in its cache. Otherwise, any worker replays the history first. The SDK runs the
handler in read-only mode: starting an activity or a timer inside it throws. This explains two
things. A query fails until the first workflow task has completed. And a query on a closed workflow
still works, because the worker replays the history. This lasts as long as the history is kept.

**Updates.** An update is not an event when it arrives. History keeps it in memory and sends it
with the next workflow task, in a separate list of **messages** next to the events. The worker runs
the validator:

- If the validator throws, the worker returns a rejection. History writes nothing about the update.
  The workflow task it came with may still show up as three task events with nothing between them.
- If it passes, the worker returns an acceptance. History writes `WorkflowExecutionUpdateAccepted`.
  After the handler finishes, History writes `...UpdateCompleted` with the result. This releases
  the caller, whose call was a long poll waiting for this result.

An update to a finished workflow is refused before any validator runs. From scratch: an inbox per
workflow, drained into the next workflow task, plus a response channel where the caller waits.

```sql
inbox(workflow_id, seq, request_id UNIQUE, payload)
```

## Why "signal, then query" is a race

```java
workflow.approve();              // as a signal
String stage = workflow.stage(); // query right after
```

The signal call returns when the server accepted it, not when the workflow processed it. The query
can run first and return the old state. An update returns after the handler ran. So it closes this
gap.

## In production

- **Duplicate signals.** A client whose signal call times out does not know if it was recorded, so
  it retries. Handlers must tolerate duplicates, for example by keying evidence by ID.
- **Signals before the workflow is ready.** A signal can arrive before `run()` reaches the code
  that uses it. Initialise fields at declaration, not at the start of `run()`. Otherwise `run()`
  overwrites what the signal set.
- **I/O in handlers.** Handlers are workflow code. Set a field, and let the main flow call
  activities.
- **Queries as a database.** Each query runs workflow code on a worker. It fails when no worker is
  up, and it is expensive at scale. For dashboards, publish state outward: search attributes, or a
  read model in a database.
- **Returning internal mutable state from a query.** Return copies.
- **Many signals grow the history.** A workflow that receives thousands of them needs
  continue-as-new (lesson 9).

## Interview questions

1. [design] A carrier webhook says a package was delivered. How does it reach the running order
   workflow, and what is recorded?

   *Answer.* The webhook handler sends a signal to the workflow, addressed by workflow ID, often
   with signal-with-start. The server records `WorkflowExecutionSignaled` with the payload. The
   handler sets state, and the workflow continues. The webhook may be retried, so the handler must
   be idempotent.

2. [core] Signal, query or update for: customer adds evidence; dashboard shows dispute status;
   reviewer approves and the UI must show the new state?

   *Answer.*
   - Evidence: signal. One-way, recorded, no answer needed.
   - Dashboard: query. Read-only, nothing recorded. At scale, a read model.
   - Approval: update. It changes state and returns the result, with validation.

3. [core] Why is "send a signal, then query" racy?

   *Answer.* The signal returns when the server accepted it, not when the workflow processed it.
   The query can read the state from before.

4. [core] A client's signal call timed out. What do you do, and what must the handler guarantee?

   *Answer.* Retry the signal. The handler must tolerate duplicates, for example by deduplicating on
   an ID in the payload. If the workflow has completed, the signal fails, and the caller must handle
   this case.

5. [core] Why validate in an update validator rather than in a signal handler?

   *Answer.* A validator rejects before acceptance: no event recorded, no state change, and the
   caller gets the error right away. A signal is recorded whether the handler likes it or not, and
   the sender never learns it was rejected.

The design article covers signals only. None of the interview sources asks about queries or
updates. So treat questions 2–5 as practice.

## Lab

```bash
mvn -q test -Dtest=L08SignalQueryUpdateTest
```

In
[`L08SignalQueryUpdateTest`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/L08SignalQueryUpdateTest.java),
a review case waits up to 7 days for approval:

- `signalChangesStateAndIsRecordedInHistory`: two signals, two `WorkflowExecutionSignaled` events.
- `queryReadsStateAndAddsNoEvents`: two queries, zero new events.
- `updateReturnsAnAnswerAndIsRecordedInHistory`: the reviewer gets an answer back. The accepted and
  completed update events are in the history.
- `validatorRejectsABadUpdateBeforeAnythingIsRecorded`: a blank reviewer is rejected with
  `WorkflowUpdateException`. No update event, state unchanged.
- `updateAfterTheWorkflowFinishedIsRefused`: `WorkflowNotFoundException`. The validator never runs.
- `queryStillWorksAfterTheWorkflowFinished`: reads `APPROVED` from a closed workflow.
- `withoutApprovalTheSevenDayTimerExpiresTheReview`: nobody acts, and the timer ends the review.

Note the setup method. It polls `stage()` until the workflow has run its first task, because a
query fails before that.

## Exercises

1. Add `reject(String reason)` as an update that returns the final stage. Test that the validator
   refuses `approve` after `reject`, and that `stage()` shows `REJECTED`.
2. Make `addEvidence(String evidenceId, String note)` ignore duplicate IDs, and test it. Say you
   later loop over the evidence to call activities. Why must the map have a stable iteration order?
3. Choose signal, query or update:
   - an operator pauses a refund for investigation;
   - a progress bar for a payout batch;
   - an agent changes the refund amount and needs the new fee back;
   - the PSP webhook "refund settled";
   - a compliance job checks whether a dispute is still open.

## Answers

Exercises:

1. In the validator, refuse when the case is already approved or rejected. The handler sets the
   stage and returns it.
2. Use a `LinkedHashMap` or a `TreeMap`, keyed by evidence ID. The iteration order decides the
   order of activity commands. An unstable order breaks replay.
3. Answers:
   - Pause: signal. One-way, recorded, survives replay.
   - Progress bar: query, or a read model if many clients poll.
   - New fee: update. It needs the recalculated fee back, with validation.
   - Webhook: signal, idempotent on the refund ID.
   - Compliance check: query.
