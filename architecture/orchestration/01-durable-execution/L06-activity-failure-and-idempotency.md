# Lesson 6 — Activity failure, timeouts, idempotency

What does the engine do when an activity throws or hangs? How do you choose the retry policy and
the timeouts? How do you make an activity safe to run twice? Module 1.2 goes deeper on failure
semantics. This lesson is the foundation.

## The unknown outcome

The worker sends the refund to the PSP, and the response never arrives. The worker cannot tell
which of these happened:

- The request never reached the PSP. No money moved.
- The PSP paid the refund, and the response was lost.
- The PSP is still working on it.

The worker has only two choices:

- Do not retry. If the request never reached the PSP, the customer never gets the refund. This is
  at-most-once.
- Retry. If the PSP already paid, the customer gets the refund twice. This is at-least-once.

Payments choose at-least-once and make the repeat harmless. That is idempotency.

## Idempotency keys

An operation is idempotent when doing it N times has the same effect as doing it once. "Set status
to REFUNDED" is idempotent. "Add 1999 to the balance" is not. You make an effect idempotent with a
key that identifies the intent. The caller sends the key with the request. The receiver stores
it, and for a key it has seen before it returns the first result and does nothing again.

Here the key is the refund ID. Every retry of this activity sends the same `r-1`, so the PSP pays
`r-1` only once:

```java
public String submitToPsp(RefundRequest r, String reservationId) {
    String idempotencyKey = r.refundId();  // "r-1"
    return psp.refund(r.paymentId(), r.amountMinor(), idempotencyKey);
}
```

A good key has three properties:

- **Stable across attempts.** Derive it from the refund ID, or generate it in the workflow with
  `Workflow.randomUUID()` and pass it in. Never make a UUID inside the activity. Never use the
  attempt number.
- **Unique per intent.** Retries of one refund share one key. Two separate refunds of one payment,
  for example two partial refunds of 30 and 20 from a payment of 99, get two keys.
- **Stored by the receiver.** Stripe-style PSPs keep keys for a window, often 24 h. For a repeat,
  they return the original response.

In your own database, the key is a unique constraint. `reserveFunds` inserts a reservation that is
unique on `refund_id`. `postLedger` writes its rows in one transaction, with a unique ledger
transaction ID. A duplicate e-mail is annoying. A duplicate refund costs money. Match the rigour to
the harm.

## What the engine does on failure

When an activity throws, the engine retries it according to its retry policy. You write no code
for this. The activity can read its attempt number
(`Activity.getExecutionContext().getInfo().getAttempt()`). Retried attempts are not written to the
history. Only the final outcome is. When retries run out, or the failure is marked non-retryable,
the history gets `ActivityTaskFailed`, and the workflow sees an `ActivityFailure`. If the workflow
does not catch it, the workflow fails.

Classify failures on purpose:

- **Transient** (503, timeout, connection reset, lock timeout): retry.
- **Permanent** (card closed, amount above capture, validation error): do not retry. Throw
  `ApplicationFailure.newNonRetryableFailure(message, type)`, or list exception types in
  `RetryOptions.setDoNotRetry`.
- **Ambiguous** ("refund pending at the PSP"): this is domain state, not an exception. Return it as
  a result. Wait for the outcome with a timer or a message (lessons 7–8).

The default retry policy, if you set none (documented): unlimited attempts, first retry after 1 s,
backoff 2.0, at most 100 s between attempts. A bug that always throws is retried for days, and
nobody notices. Always set a maximum or an overall deadline.

A retry policy is a model of the outage you expect to survive. Ours (200 ms, x2, 5 attempts) covers
about 3 s. This is enough for a blip, and useless against a 15-minute PSP outage. For that, you need
a longer schedule. Or you need a decision in the workflow after the failure: park the refund, alert,
wait.

## The four timeouts

- **Start-to-close** covers one attempt, from the moment a worker takes it to its result. It fires
  on a hung call or a dead worker, and the next attempt is scheduled. Set it a bit above the worst
  normal duration. Too small cuts off healthy calls and repeats them. Too large slows recovery after
  a crash (the crash lab: 30 s timeout, 31 s recovery).
- **Schedule-to-close** covers the whole step, across all attempts. It is your overall deadline,
  for example 15 minutes for the PSP step. After it, the workflow decides something else.
- **Schedule-to-start** is the time a task waits in the queue before any worker takes it. A retry
  would wait in the same queue. So usually leave it unset, and alert on queue latency instead.
- **Heartbeat** is the maximum silence between heartbeats from a long activity. A 20-minute export
  calls `Activity.getExecutionContext().heartbeat(progress)` every few seconds. With a 10 s
  heartbeat timeout, a dead worker is detected in about 10 s, not 20 minutes. The retry can read
  the last reported progress.

Every activity needs start-to-close or schedule-to-close.

A timeout makes the engine give up on an attempt. It does not stop the work. The old attempt may
still run, or its request may still be in flight at the PSP, while the next attempt starts. This is
the second reason activities must be idempotent.

## Under the hood

An activity task carries an opaque **task token**: the serialized namespace (Temporal's tenant),
workflow ID, run ID, `scheduled_event_id` and attempt number. The worker sends the same token back
with `RespondActivityTaskCompleted` or `RespondActivityTaskFailed`. History looks up the pending
activity in mutable state. If it is gone, or the attempt number differs, the call is rejected with
"not found". This is how the engine ignores the late result of an attempt that already timed out.
The work is not stopped, but its answer is thrown away.

Retries run on the server. On a failure, the SDK sends a `Failure`: message, stack trace,
`ApplicationFailureInfo` with `type` and `non_retryable`, and the cause chain. History checks it
against the retry policy. It computes the next delay as
`min(initialInterval * backoffCoefficient^(attempt-1), maximumInterval)`. It checks that the
schedule-to-close deadline leaves room for that delay. If a retry is allowed, History increments
the attempt in the pending activity, stores the last failure, and creates a timer task for the
retry. No event is written. Each timeout is a timer task too, tagged with the attempt it belongs
to. A timer that fires for an old attempt is ignored.

The activity sends heartbeats, not the server: your code calls `heartbeat(details)`, and the SDK
sends `RecordActivityTaskHeartbeat`. For each activity that has started but not finished, the server
keeps a record, the pending activity. A heartbeat writes its time and details there. The time resets
the heartbeat timeout; the next attempt reads the details. The SDK does not send every call: with a
10 s heartbeat timeout it sends at most one every 8 s, with the latest details. If the attempt has
already timed out, the server answers "not found", and `heartbeat()` throws. This is the only way a
running activity learns that the engine gave up on it. A heartbeat is a poll, not a push: an
activity that never heartbeats runs to the end, even when nobody needs its result. The response also
reports a cancel from the workflow; then `heartbeat()` throws a cancellation exception. Nothing is
forced: the exception reaches your code, and you normally let it end the activity.

On the receiving side, idempotency keys live in a table like this:

```sql
idempotency(key PRIMARY KEY, request_hash, status, response, created_at)
```

Insert the key as `IN_PROGRESS` before doing the work. Store the response after. A repeat with a
finished key returns the stored response. A repeat while the key is in progress gets a conflict. A
different `request_hash` under the same key is an error.

## In production

- **Unbounded retries hide bugs.** A poison input retries forever, holds a slot and fills the logs.
- **Retry storms.** Thousands of workflows retry the same failing PSP every second and make the
  outage worse. Use backoff with a cap, and rate-limit the queue.
- **Timeouts that are too short** cause duplicate calls with no crash at all.
- **Exhausted retries do not prove the call failed.** The first attempt may have succeeded at the
  PSP. The right state is "outcome unknown, reconcile", not "not refunded".
- **An idempotency check in your own code races.** "Look in our DB, then call the PSP" races with a
  concurrent attempt. The receiver must enforce the key, or a unique constraint must.
- **A heartbeat checkpoint must describe committed progress**, not work that is still pending.

## Interview questions

1. [practice] The PSP committed the charge, but Temporal has no completion result. What should the
   second attempt do?

   *Answer.* Send the same idempotency key as the first attempt. Then the PSP returns the existing
   charge instead of creating another one. The key must be stable for the business operation, not
   per attempt.

2. [practice] An activity allows 10 s per attempt. Does it finish within 10 s overall?

   *Answer.* No. Start-to-close limits one attempt. With retries, the step can take several attempts
   plus backoff. Schedule-to-close limits the whole step. Heartbeats detect an attempt that stopped
   making progress.

3. [guide] Design idempotent execution for a step that calls an external payment API.

   *Answer.* Generate a key per business intent (the refund ID). Pass it to the provider on every
   attempt. Store the provider's reference. Enforce uniqueness on your side with a constraint. Treat
   a timeout as "unknown", and resolve it by looking the payment up by key.

4. [practice] Retries are exhausted for the PSP step. Can you mark the refund as not paid?

   *Answer.* No. The first attempt may have succeeded, and only its response was lost. Mark the
   outcome as unknown and reconcile: query the PSP by idempotency key, or wait for its webhook.

5. [core] Why is the attempt number a bad idempotency key?

   *Answer.* It changes on every retry. The receiver sees each attempt as a new request and cannot
   deduplicate.

6. [core] Which timeout limits recovery after a worker crash in the middle of an activity, and how
   do you shorten it?

   *Answer.* Start-to-close, with schedule-to-close as an overall cap. Add heartbeats with a short
   heartbeat timeout. Then silence is noticed within that timeout.

## Lab

```bash
mvn -q test -Dtest=L06RetriesAndFailuresTest
```

[`L06RetriesAndFailuresTest`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/L06RetriesAndFailuresTest.java)
has one activity, backed by `FakePsp`. A test tells it to fail the first N calls with a 503, or
every call with a closed card. Retry policy: 4 attempts, 1 s, then x2.

- `transientFailuresAreRetriedAndOnlyTheSuccessIsRecorded`: two 503s, then success. Attempts 1, 2
  and 3. The history has one scheduled and one completed activity, and no `ActivityTaskFailed`.
- `nonRetryableFailureIsNotRetriedAndFailsTheWorkflow`: one attempt, and `ActivityTaskFailed` in
  the history. The client gets `WorkflowFailedException`, caused by `ActivityFailure`, caused by
  `ApplicationFailure` of type `CardClosed`.
- `retriesStopAtMaximumAttemptsAndTheFailureReachesTheWorkflow`: exactly 4 attempts, then failure.
- `workflowCanCatchTheActivityFailureAndReturnABusinessResult`: the workflow catches
  `ActivityFailure` and returns `REFUND_FAILED:CardClosed`. So it completes instead of failing.

On the real server: add a property `refund.psp-fail-first=3` to `RefundActivitiesImpl` that throws
on the first three calls. In `RefundWorkflowImpl`, set the initial interval to 10 s, so the retries
are slow enough to watch. Start a refund, and describe it every second:

```bash
temporal workflow start --type RefundWorkflow \
  --task-queue refund-task-queue --workflow-id refund-l6-1 \
  --input '{"refundId":"r-1","paymentId":"p-1",
            "amountMinor":1999,"currency":"EUR"}'
while true; do temporal workflow describe --workflow-id refund-l6-1; sleep 1; done
```

Watch the pending activity's attempt number and last failure change, while the history stays the
same. Stop the loop with Ctrl+C.

## Exercises

1. Make the fake PSP survive worker restarts. Move its map into a `FakePsp` class that writes to a
   file in `/tmp`. The file plays the PSP's own storage. Run the crash lab again. How many PSP
   calls happen, and how many refunds at the "PSP"?
2. Choose start-to-close, schedule-to-close and heartbeat for:
   - validate: local DB read, p99 20 ms;
   - submitToPsp: p99 4 s, outages up to 10 minutes;
   - a nightly 20-minute settlement export;
   - notifyCustomer: p99 2 s, duplicates acceptable.
3. Each step below is an activity, so it can run twice, sometimes at the same time. Is it safe?
   If not, make it safe within the stated limits.
   - `UPDATE refunds SET status='SENT' WHERE id=?`
   - `INSERT INTO ledger(refund_id, amount)`. The ledger table belongs to another team: you cannot
     add a constraint or an index.
   - `POST /v1/refunds` to a legacy PSP that has no idempotency keys. It can look refunds up by
     your reference.
   - `redis.incr("refund-count")`, shown on a dashboard.

## Answers

Exercises:

1. Two calls, one refund. The second call finds the key already stored and returns the first
   reference. Calls can repeat. Effects must not.
2. Rule of thumb: start-to-close well above p99, so a slow but healthy attempt is not cut off and
   repeated; schedule-to-close is how long the step is still worth retrying; a heartbeat only for
   long work, where waiting for start-to-close would take too long to notice a dead worker.
   - validate: start-to-close 2 s, 100 times p99, so a stuck read fails fast and is retried.
     Schedule-to-close 1 minute: if the database is down longer, fail instead of retrying for
     days. No heartbeat: it takes milliseconds.
   - submitToPsp: start-to-close 30 s, several times p99. Cutting a slow call short sends a second
     refund request. Schedule-to-close 15 minutes, longer than a 10-minute outage, so retries
     outlast it. No heartbeat: one HTTP call has no progress to report.
   - Export: start-to-close 40 minutes, above the longest run. Heartbeat 30 s: without it, a dead
     worker is noticed only after 40 minutes. Schedule-to-close about 3 hours: room for a few
     retries, still done before the next night.
   - notifyCustomer: start-to-close 10 s, several times p99. Schedule-to-close 10 minutes: a late
     message is worth little, and duplicates are fine, so retry freely until then. No heartbeat.
3. Answers:
   - `UPDATE`: safe. A second run writes the same value.
   - `INSERT`: not safe. In one transaction, lock the refund's row in `refunds` with `SELECT ...
     FOR UPDATE`, then insert only if the ledger has no row for that `refund_id`. Without the
     lock, two concurrent attempts both see "no row" and both insert.
   - `POST`: cannot be made fully safe. Before each attempt, look the refund up by your reference
     and return it if found. That misses an attempt still in flight at the PSP, so run one attempt
     per refund at a time, and let a daily reconciliation catch what slips through.
   - `incr`: not safe. Count unique IDs instead: `SADD counted-refunds <refundId>`, and show
     `SCARD`.
