# Session 1 — The problem: why a plain refund breaks

A refund is five steps across systems that cannot commit together. This session shows the two
failures that follow from that and what any fix has to provide.

## Five steps, no shared transaction

Refunding 19.99 EUR in a real payment system:

1. Validate: is the payment refundable, is the amount within what was captured?
2. Reserve: mark the amount as being refunded, so a second request cannot take it too.
3. Call the PSP: the payment provider moves money back to the card.
4. Post to the ledger: record the movement in your own books.
5. Notify the customer.

The PSP never joins your transaction. So there is always a point where money has moved and your
system has not recorded it yet. A process can die at exactly that point: a deploy, an OOM kill, a node eviction, `kill -9`.
From the code's point of view all of these are the same thing: execution stops at an arbitrary
line and never resumes.

## The two failures

**Crash between PSP and ledger.** The customer has the money, your books say nothing happened.
Reconciliation finds the gap at the end of the day and someone spends an hour on it.

**Retry the whole thing after restart.** The PSP is called again: the customer is refunded twice,
and the ledger still has one entry. Retrying made it worse, because the retry did not know which
steps had already run. That knowledge lived in the process that died.

## Four ways teams fix it

- **Status column plus a cron job.** `refund.status = PSP_SENT`, a job picks up stuck rows. Works
  for one flow. With many flows you are rebuilding a workflow engine: locking so two job instances
  do not take the same row, timeouts, retries, visibility.
- **Chain of queue consumers.** Each step publishes the message that triggers the next. The process
  exists only implicitly across queues; "where is refund 17?" has no good answer.
- **Saga with an orchestrator.** One component owns the order of steps and the compensations. The
  right shape; the open question is how the orchestrator persists its own progress.
- **Durable execution** (Temporal, Restate, Azure Durable Functions; Step Functions, Camunda and
  Conductor solve the same problem with a state machine or diagram instead of code). You write the
  sequence as ordinary code; the engine records each finished step and resumes the code after a
  crash. The price is a new mental model and rules about what workflow code may do (sessions 2–4).

Whatever the tool, a fix needs four properties:

1. Durable progress: "step 3 finished" is stored outside the process.
2. Resume: after a crash something continues from that stored progress.
3. No lost step, no silent repeat of a finished step.
4. Visibility: you can ask where refund 17 is and get an exact answer.

Note what is not on the list: "each step runs exactly once". No engine can promise that for a call
to an external system. If the request was sent and the response was lost, the engine can only
retry (maybe paying twice) or give up (maybe never paying). Durable execution gives at-least-once
steps; you make them safe with idempotency keys (session 6).

## Under the hood

Every durable-execution engine reduces to one primitive: a log of step results keyed by workflow
ID, and a rule that a step is looked up before it runs and appended after it finishes. The smallest
version is two tables, `workflow(id, status, input, lease_owner, lease_until)` and
`step_result(workflow_id, seq, name, output, PRIMARY KEY (workflow_id, seq))`, and one function:
`<T> T step(String name, Supplier<T> fn)` increments a counter, selects the row for that `seq`,
returns the stored output if it exists, otherwise runs `fn` and inserts the row. Recovery is a
scanner that takes over workflows with an expired lease
(`UPDATE workflow SET lease_owner = :me, lease_until = now() + 30s WHERE id = :id AND lease_until < now()`)
and calls the workflow function again from the top. Libraries such as DBOS work this way on
PostgreSQL.

The sketch already shows the two hard parts. The gap between `fn` returning and the insert
committing is the "crash between PSP and ledger" window, moved but not removed, so a step can run
twice and needs an idempotency key. And a lease alone is not enough: a worker frozen by a long GC
pause wakes up after its lease expired and keeps writing while a second worker runs the same
workflow. The fix is a fencing token: each takeover increments a `lease_version`, and every insert
checks it (`... WHERE workflow.lease_version = :mine`), so the stale worker's writes fail.

What Temporal adds on top of this sketch: the workflow does not hold a thread or a lease while it
waits. Progress is split into short tasks handed out through queues, waits become server-side
timers, messages are appended to the same log, and the log is sharded across servers. Sessions 2–9
take these parts one at a time.

## In production

The cron-and-status-column design is what most teams already run. Its typical incidents: two job
instances process the same row, a step that takes longer than the job interval is started again, a
row stuck in an intermediate status that nobody notices, and no record of how a row got where it
is. Each of these comes back in a later session as something the engine handles for you.

## Interview questions

1. [guide] How would you make a multi-step payment process survive a process restart?

   *Answer.* Persist progress after every step outside the process, resume from it after a restart,
   and make each step safe to repeat (idempotency keys), because the step in flight at the crash
   may run again.

2. [practice] "Temporal gives exactly-once payments." What is wrong with that answer?

   *Answer.* Durable orchestration cannot make an external endpoint transactional. When a PSP
   call's result is unknown, the engine retries; only an idempotency key on the PSP side stops a
   second payment. The honest claim is at-least-once execution plus idempotent steps.

3. [core] Why can't a database transaction make a refund atomic?

   *Answer.* The PSP does not take part in your transaction. You can make your own writes atomic,
   never "money left the PSP" together with "row written in our database".

4. [core] In the "retry everything" failure, what exactly did the retry not know?

   *Answer.* That the PSP step had already happened. Its only record was in memory of the process
   that died. Moving that record out of the process is what durable execution is for.

## Lab

[`S01NaiveRefundTest`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/S01NaiveRefundTest.java)
is plain Java, no framework. A `World` object stands in for the PSP and the ledger, and an
exception stands in for the process dying. Both tests assert the bad outcome.

```bash
mvn -q test -Dtest=S01NaiveRefundTest
```

Then change it (and throw the changes away afterwards):

- Make the service skip the PSP call when `pspRefunds` already contains the refund ID. Does that
  fix the double refund? What happens if the crash lands between the check and the call, or if two
  instances run the refund at the same time?
- Add a reserve step before the PSP call and crash right after it. What state is left, and what
  does a naive retry do to it?

## Exercises

1. Take a multi-step process you have built (payout, onboarding, order fulfilment). For each gap
   between steps, write what is true in the world if the process dies there. Which gaps lose money,
   which pay twice, which are harmless? Which of the four approaches did that system use? This is
   your interview story for module 3.
2. A team runs the status-column design for 50 flows across 3 teams. Name the three incidents you
   expect first and what each would need (locking, leases, timeouts, alerting).
