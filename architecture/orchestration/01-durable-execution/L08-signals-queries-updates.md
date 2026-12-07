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
follows right away.

A signal call can also be retried by the client, a kind of retry that earlier lessons did not
show. Those were server retries of tasks. Here the client SDK in your service resends its own gRPC
call when the response is lost: the server may have recorded the signal, but the client cannot
tell. Each signal call carries a request ID, which every resend reuses, and History keeps recent
IDs in mutable state. So a resend does not deliver the signal twice. A second call from your own
code gets a new ID, so your handler still has to tolerate duplicates. On replay, a signal
is delivered at its position in the history. So state built from signals is rebuilt exactly.
Signalling a workflow that does not exist or is closed fails. That is a problem when the caller
does not know whether the workflow exists yet. Example: a webhook "evidence uploaded" for payment
`p-1`. If it is the first one, the dispute workflow `dispute-p-1` must be started; if not, it must
only get the signal. Checking first and then starting is a race: two webhooks at once both see "no
workflow", and both try to start it.

Signal-with-start is one call that does both: if the workflow with this ID is running, it only
signals it; otherwise it starts it, and the signal is its first input. History does it in one
transaction, so there is never a second workflow or a lost signal. In Java, with `dispute` a stub
created with workflow ID `dispute-p-1`:

```java
BatchRequest request = client.newSignalWithStartRequest();
request.add(dispute::run, "p-1");             // start, if dispute-p-1 is not running
request.add(dispute::addEvidence, "e-42");    // the signal, always delivered
client.signalWithStart(request);
```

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

A workflow task is one turn of the workflow code, not a business step. If no task is pending,
History creates one just for the update. If one is pending, for example after a timer fired, the
update rides along with it. The worker then does everything in one turn, on one thread. The
validator runs first, before any workflow code moves. If it passes, the handler and the main code
that the timer unblocked take turns, switching only where one of them blocks. Both send their
commands back in the same completion call, together with the acceptance and, if the handler has
finished, the result. History writes the accepted update at its position among the events, so
replay runs it in the same order. Do not rely on which of the two runs first: if the handler
needs a certain state, check it in the validator, or wait for it with `Workflow.await`.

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

The setup method (`start()`, with `@BeforeEach`) starts the workflow and returns at once. The first
query in a test may arrive before the worker has run the workflow's first task. The server holds
it until that task completes, so the test needs no wait (`queryReadsStateAndAddsNoEvents`).

## Exercises

1. Add `reject(String reason)` as an update that returns the final stage. Test that the validator
   refuses `approve` after `reject`, and that `stage()` shows `REJECTED`.
2. Make `addEvidence(String evidenceId, String note)` ignore duplicate IDs, and test it. Say you
   later loop over the evidence to call activities. Why must the map have a stable iteration order?
3. Choose signal, query or update:
   - a compliance job checks whether a dispute is still open;
   - an agent changes the refund amount and needs the new fee back;
   - the PSP webhook "refund settled";
   - a progress bar for a payout batch;
   - an operator pauses a refund for investigation.

## Answers

Exercises:

1. In the validator, refuse when the case is already approved or rejected. The handler sets the
   stage and returns it.
2. Use a `LinkedHashMap` or a `TreeMap`, keyed by evidence ID. The iteration order decides the
   order of activity commands. An unstable order breaks replay.
3. Answers:
   - Compliance check: query.
   - New fee: update. It needs the recalculated fee back, with validation.
   - Webhook: signal, idempotent on the refund ID.
   - Progress bar: query, or a read model if many clients poll.
   - Pause: signal. One-way, recorded, survives replay.
