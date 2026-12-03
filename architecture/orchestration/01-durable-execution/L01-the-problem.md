# Lesson 1 — The problem: why a plain refund breaks

A refund has five steps. They run in different systems, and these systems cannot commit together.
This lesson shows the two failures that come from this. Then it lists what any fix must give you.

## Five steps, no shared transaction

Here is a refund of 19.99 EUR in a real payment system:

1. Validate. Is the payment refundable? Is the amount within what was captured?
2. Reserve. Mark the amount as "being refunded", so a second request cannot take it too.
3. Call the PSP. The payment provider sends the money back to the card.
4. Post to the ledger. Record the movement in your own books.
5. Notify the customer.

The PSP never joins your transaction. So there is always a moment when the money has moved, but
your system has not recorded it yet. The process can die at exactly this moment. A deploy, an OOM
kill, a node eviction, `kill -9`: for the code, all of them are the same. Execution stops at some
line and never continues.

## The two failures

**Crash between PSP and ledger.** The customer has the money. Your books say nothing happened.
Reconciliation finds the gap at the end of the day, and someone spends an hour on it.

**Retry everything after restart.** The PSP is called again. The customer gets the refund twice,
and the ledger still has one entry. The retry made it worse. It did not know which steps had
already run, because that knowledge lived in the process that died.

## Four ways teams fix it

- **Status column and a cron job.** You set `refund.status = PSP_SENT`, and a job picks up stuck
  rows. This works for one flow. With many flows, you are building a workflow engine yourself: you
  need locking so two job instances do not take the same row, plus timeouts, retries and
  visibility.
- **Chain of queue consumers.** Each step publishes the message that starts the next step. The
  process exists only implicitly, spread across queues. "Where is refund 17?" has no good answer.
- **Saga with an orchestrator.** One component owns the order of steps and the compensations. This
  is the right shape. The open question is how the orchestrator stores its own progress.
- **Durable execution.** Examples: Temporal, Restate, Azure Durable Functions. Step Functions,
  Camunda and Conductor solve the same problem with a state machine or a diagram instead of code.
  You write the steps as normal code. The engine records each finished step and continues the code
  after a crash. The price: a new mental model, and rules for what workflow code may do (lessons
  2–4).

Whatever tool you pick, the fix needs four properties:

1. Durable progress. "Step 3 finished" is stored outside the process.
2. Resume. After a crash, something continues from that stored progress.
3. No lost step, and no silent repeat of a finished step.
4. Visibility. You can ask where refund 17 is and get an exact answer.

Look at what is not on the list: "each step runs exactly once". No engine can promise this for a
call to an external system. Say the request was sent and the response was lost. The engine can
retry, and maybe pay twice. Or it can give up, and maybe never pay. Durable execution gives you
at-least-once steps. You make them safe with idempotency keys (lesson 6).

## Under the hood

Every durable execution engine comes down to one idea: a log of step results per workflow. Before
a step runs, the engine looks for its result in the log. After the step finishes, the engine adds
the result to the log.

The smallest version is two tables and one function:

```sql
workflow(id, status, input, lease_owner, lease_until)
step_result(workflow_id, seq, name, output, PRIMARY KEY (workflow_id, seq))
```

`<T> T step(String name, Supplier<T> fn)` increments a counter and reads the row for that `seq`. If
the row exists, it returns the stored output. If not, it runs `fn` and inserts the row. The counter
starts at 0 on every run, so the third `step()` call always maps to row 3. A lease is a lock with an
expiry: the process running a workflow holds it and renews it, and if the process dies, the lease
runs out on its own. Recovery is a scanner. It takes over workflows whose lease has expired, and
runs the workflow function again from the first line:

```sql
UPDATE workflow SET lease_owner = :me, lease_until = now() + interval '30 seconds'
WHERE id = :id AND lease_until < now()
```

Libraries like DBOS work this way on PostgreSQL.

This small sketch already shows the two hard parts. First, there is a gap between `fn` returning
and the insert committing. This is the same "crash between PSP and ledger" window. It moved, but it
did not go away. So a step can run twice, and it needs an idempotency key. Second, a lease is not
enough. A worker can freeze in a long GC pause, wake up after its lease expired, and keep writing.
At the same time, a second worker runs the same workflow. The fix is a fencing token. Each takeover
increments `lease_version`, and every insert checks it (`... WHERE workflow.lease_version = :mine`).
The old worker's writes then fail.

One limit of the sketch: a workflow holds its process and its lease from the first step to the
last. A refund that waits two days for the PSP holds them for two days. Temporal removes this, and
the next lessons show how.

## In production

Most teams already run the cron-and-status-column design. Its typical incidents:

- Two job instances process the same row.
- A step takes longer than the job interval, so the job starts it again.
- A row is stuck in a middle status, and nobody notices.
- Nobody can say how a row got into its current status.

Each of these comes back in a later lesson, as something the engine handles for you.

## Interview questions

1. [guide] How would you make a multi-step payment process survive a process restart?

   *Answer.* Store progress outside the process after every step. After a restart, continue from
   it. Make each step safe to repeat with idempotency keys, because the step that was running at
   the crash may run again.

2. [practice] "Temporal gives exactly-once payments." What is wrong with this answer?

   *Answer.* Orchestration cannot make an external endpoint transactional. When the result of a PSP
   call is unknown, the engine retries. Only an idempotency key on the PSP side stops a second
   payment. The honest claim is at-least-once execution plus idempotent steps.

3. [core] Why can't a database transaction make a refund atomic?

   *Answer.* The PSP is not part of your transaction. You can make your own writes atomic. You
   cannot make "money left the PSP" and "row written in our database" atomic together.

4. [core] In the "retry everything" failure, what exactly did the retry not know?

   *Answer.* That the PSP step had already happened. The only record of it was in the memory of the
   process that died. Durable execution exists to move this record out of the process.

## Lab

[`L01NaiveRefundTest`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/L01NaiveRefundTest.java)
is plain Java, with no framework. A `World` object plays the PSP and the ledger. An exception plays
the process dying. Both tests assert the bad outcome.

```bash
mvn -q test -Dtest=L01NaiveRefundTest
```

Then change the code. Throw the changes away afterwards.

- Make the service skip the PSP call when `pspRefunds` already contains the refund ID. Does this
  fix the double refund? What if the crash happens between the check and the call? What if two
  instances run the same refund at the same time?
- Add a reserve step before the PSP call, and crash right after it. What state is left? What does
  a naive retry do to it?

## Exercises

1. Take a multi-step process you built: a payout, onboarding, order fulfilment. For each gap
   between steps, write what is true in the world if the process dies there. Which gaps lose money?
   Which pay twice? Which are harmless? Which of the four approaches did that system use? This is
   your interview story for module 3.
2. A team runs the status-column design for 50 flows across 3 teams. Name the first three incidents
   you expect, and what each one needs: locking, leases, timeouts or alerting.
