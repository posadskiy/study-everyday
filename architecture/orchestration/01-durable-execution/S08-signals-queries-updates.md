# Session 8 — Signals, queries, updates

A dispute workflow runs for up to 30 days. Meanwhile the outside world wants to tell it something
("evidence uploaded"), ask it something ("what stage?"), and ask it to do something and answer
("approve; did it work, and what is the state now?"). Temporal has one message type for each.

## The three

A **signal** is a one-way message that changes state. The client call returns when the server has
accepted and recorded it (`WorkflowExecutionSignaled`), not when the workflow has handled it. No
return value.

A **query** is a read-only question. A worker runs the query handler against the workflow's current
state and returns the answer. Nothing is recorded.

An **update** is a request that changes state and returns a result. The caller blocks until the
handler finishes. It can have a validator that rejects the request before anything is recorded.
Accepted updates are recorded (`WorkflowExecutionUpdateAccepted` and `...UpdateCompleted`).

To choose, ask: does the caller need an answer, and must the message change state? No answer and a
state change: signal. An answer and no change: query. An answer and a change: update.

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

All handlers run on the workflow thread under the same determinism rules as the workflow code.
`SignalWorkflowExecution` goes to History, which appends `WorkflowExecutionSignaled` and schedules a
workflow task if none is pending. If a workflow task is running on a worker at that moment, the
signal is buffered and written when that task completes, and a new task follows right away. The
client sends a request ID with each signal, and History keeps recent IDs in mutable state, so a
client retry does not deliver the signal twice. On replay a signal is delivered at its position in
the history, so state built from signals is rebuilt exactly. Signalling a workflow that does not
exist or is closed fails. Signal-with-start creates the execution and appends the signal in one
History transaction.

A query goes to Matching and is routed to the sticky queue of the worker that has the execution
cached; otherwise any worker replays the history first. The SDK runs the handler in read-only mode:
starting an activity or a timer inside it throws. That is why a query fails until the first
workflow task has completed, and why a query on a closed workflow still works (it replays the
history) for as long as the history is retained.

An update is not an event when it arrives. History keeps it in an in-memory registry and attaches it
to the next workflow task as a protocol **message**, separate from the events. The worker runs the
validator; if it throws, the worker returns a rejection and History writes nothing about the update
(the workflow task it rode on may still appear as an empty triplet). If it passes, the worker
returns an acceptance, History writes `WorkflowExecutionUpdateAccepted`, and after the handler
finishes, `...UpdateCompleted` with the result, which releases the caller's long-poll. An update to
a finished workflow is refused before any validator runs. From scratch: an inbox per workflow
(`inbox(workflow_id, seq, request_id UNIQUE, payload)`) drained into the next workflow task, plus a
response channel for the caller that waits.

## Why "signal, then query" is a race

```java
workflow.approve();              // as a signal
String stage = workflow.stage(); // query right after
```

The signal call returns when the server accepted it, not when the workflow processed it. The query
can run first and return the old state. An update returns after the handler ran, so it closes that
gap.

## In production

- **Duplicate signals.** A client whose signal call times out does not know whether it was
  recorded, and retries. Handlers must tolerate duplicates, for example by keying evidence by ID.
- **Signals before the workflow is ready.** A signal can arrive before `run()` reaches the code
  that uses it. Initialise fields at declaration, not at the start of `run()`, or `run()` will
  overwrite what the signal set.
- **I/O in handlers.** Handlers are workflow code. Set a field; let the main flow call activities.
- **Queries as a database.** Each query runs workflow code on a worker, fails when no worker is up,
  and is expensive at scale. For dashboards, publish state outward (search attributes, a read model
  in a database).
- **Returning internal mutable state from a query.** Return copies.
- **Many signals grow the history**; a workflow that receives thousands needs continue-as-new
  (session 9).

## Interview questions

1. [design] A carrier webhook says a package was delivered. How does it reach the running order
   workflow, and what is recorded?

   *Answer.* The webhook handler sends a signal to the workflow, addressed by workflow ID (often
   signal-with-start). The server records `WorkflowExecutionSignaled` with the payload; the handler
   sets state and the workflow continues. Because the webhook may be retried, the handler must be
   idempotent.

2. [core] Signal, query or update for: customer adds evidence; dashboard shows dispute status;
   reviewer approves and the UI must show the new state?

   *Answer.* Signal (one-way, recorded, no answer needed); query (read-only, nothing recorded, or a
   read model at scale); update (changes state and returns the result, with validation).

3. [core] Why is "send a signal, then query" racy?

   *Answer.* The signal returns when the server accepted it, not when the workflow processed it;
   the query can read the state from before.

4. [core] A client's signal call timed out. What do you do, and what must the handler guarantee?

   *Answer.* Retry the signal. The handler must tolerate duplicates, for example by deduplicating
   on an ID in the payload. If the workflow has completed, the signal fails, and the caller has to
   handle that case.

5. [core] Why validate in an update validator rather than in a signal handler?

   *Answer.* A validator rejects before acceptance: no event recorded, no state change, and the
   caller gets the error synchronously. A signal is recorded whether or not the handler likes it,
   and the sender never learns it was rejected.

The design article covers signals only. None of the interview sources asks about queries or updates,
so treat questions 2–5 as practice.

## Lab

```bash
mvn -q test -Dtest=S08SignalQueryUpdateTest
```

In
[`S08SignalQueryUpdateTest`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/S08SignalQueryUpdateTest.java),
a review case waits up to 7 days for approval:

- `signalChangesStateAndIsRecordedInHistory`: two signals, two `WorkflowExecutionSignaled` events.
- `queryReadsStateAndAddsNoEvents`: two queries, zero new events.
- `updateReturnsAnAnswerAndIsRecordedInHistory`: the reviewer gets an answer back; accepted and
  completed update events are in the history.
- `validatorRejectsABadUpdateBeforeAnythingIsRecorded`: a blank reviewer is rejected with
  `WorkflowUpdateException`; no update event, state unchanged.
- `updateAfterTheWorkflowFinishedIsRefused`: `WorkflowNotFoundException`; the validator never runs.
- `queryStillWorksAfterTheWorkflowFinished`: reads `APPROVED` from a closed workflow.
- `withoutApprovalTheSevenDayTimerExpiresTheReview`: nobody acts, and the timer ends the review.

Note the setup method: it polls `stage()` until the workflow has run its first task, because a query
fails before that.

## Exercises

1. Add `reject(String reason)` as an update that returns the final stage. Test that `approve` after
   `reject` is refused by the validator and that `stage()` shows `REJECTED`.
2. Make `addEvidence(String evidenceId, String note)` ignore duplicate IDs, and test it. If you later
   loop over the evidence to call activities, why must the map have a stable iteration order?
3. Choose signal, query or update: an operator pauses a refund for investigation; a progress bar for
   a payout batch; an agent changes the refund amount and needs the new fee back; the PSP webhook
   "refund settled"; a compliance job checks whether a dispute is still open.

## Answers

Exercises:

1. In the validator, refuse when the case is already approved or rejected; the handler sets the
   stage and returns it.
2. Use a `LinkedHashMap` or a `TreeMap` keyed by evidence ID. Iteration order decides the order of
   activity commands; an unstable order breaks replay.
3. Signal (one-way, recorded, survives replay). Query, or a read model if many clients poll.
   Update (needs the recalculated fee back, validated). Signal, idempotent on the refund ID. Query.
