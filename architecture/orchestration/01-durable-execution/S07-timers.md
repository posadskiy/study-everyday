# Session 7 — Durable timers

How to wait 24 hours, or 30 days for evidence, without holding a thread, and the pattern behind
most business deadlines: race an event against a timer.

## A wait is a command

Payments are full of waiting: a 24 h cooling-off period, a 30-day chargeback evidence deadline, a
retry after a 15-minute outage, settlement on T+2. With `Thread.sleep` the process holds a thread
for days and the wait dies on the next deploy. With a cron job and a status column you are
rebuilding an engine.

In a workflow, `Workflow.sleep(Duration.ofHours(24))` is a command. The worker returns "start timer
24 h"; the server records `TimerStarted` and owns the timer from then on. The workflow has nothing
to do, the worker can drop it from memory, and a million sleeping workflows cost storage, not CPU.
When the time comes, the server records `TimerFired` and schedules a workflow task. Whichever worker
takes it replays the code if needed and continues after the `sleep` line. The timer survives worker
crashes, deploys and workers being off for a week; if nobody is polling when it fires, the task
waits in the queue.

On replay, `Workflow.sleep` returns immediately when `TimerFired` is already in the history, just
as an activity call returns its recorded result.

## Waiting for an event or a deadline

The most useful timer pattern is a race:

```java
boolean arrived =
    Workflow.await(Duration.ofDays(30), () -> evidence);
if (arrived) {
    activities.step("represent");
    return "REPRESENTED";
}
activities.step("accept-liability");
return "ACCEPTED_AFTER_DEADLINE";
```

`Workflow.await(timeout, condition)` blocks until the condition is true or the timeout passes, and
returns which one happened. The condition is re-evaluated whenever workflow state may have changed.

Here the event is a **signal**: a message a client sends into a running workflow, such as "the
merchant uploaded evidence". It is a method annotated `@SignalMethod` on the workflow interface. The
client calls it on a workflow stub, the server records `WorkflowExecutionSignaled`, and a worker
runs the method inside the workflow. The handler only sets a field (`evidence = true`); the main
code reacts. Session 8 covers signals and the other message types.

Every business wait needs a deadline and a defined action when it expires. A wait without one
leaks: the workflow stays open forever when the other party never answers.

Two clocks: workflow time (`Workflow.currentTimeMillis()`) is deterministic and is what decisions
use; wall time is not allowed in workflow code. Store a deadline as an instant in a field
(start + 30 days) instead of recomputing it from "now".

## Under the hood

A timer is two records on the History shard, written in the same transaction as `TimerStarted`: a
pending timer in mutable state (timer ID, fire time) and a **timer task** in the shard's timer
queue (`timer_tasks` in the SQL schema, ordered by fire time). A timer queue processor per shard
reads ahead a window of due tasks into memory, and when one is due it checks the pending timer still
exists (a cancelled timer leaves its task behind; it is skipped), then writes `TimerFired` and
schedules a workflow task in one transaction. Firing is "at or after" the deadline: a worker still
has to pick up the workflow task, so do not use timers for sub-second precision.

`Workflow.await(timeout, condition)` is a timer plus a condition. The SDK issues a start-timer
command and re-evaluates the condition after every batch of events the runner applies. If the
condition turns true first, the code continues and the SDK issues a cancel-timer command
(`TimerCanceled` in the history); if the timer fires first, `await` returns `false`. The condition
must read only workflow state, so it gives the same answer on replay.

In tests, the in-process test server keeps a virtual clock: when every workflow is blocked and no
activity is running, it jumps to the next timer, so thirty days pass in milliseconds;
`env.sleep(Duration)` moves it by hand. A real server waits real time. From scratch:
`timers(fire_at, workflow_id, timer_id)` with an index on `fire_at`, a loop that claims due rows
with `FOR UPDATE SKIP LOCKED`, and a fire step that is idempotent (check the timer is still pending
before appending the event). Systems that need many short timers in memory use a hierarchical
timing wheel instead of a sorted table.

## In production

- **Loops of sleeps grow the history.** A monthly statement loop
  (`while (true) { generate(); sleep(30 days); }`) is fine for years. The same loop every minute
  hits the history limit within weeks. Long-lived loops need continue-as-new (session 9: end the
  run and start a fresh one with the same ID and an empty history) or a Temporal Schedule, which
  starts a new workflow per tick (module 3.1).
- **Polling loops instead of one timer.** `while (!evidence) sleep(1 hour)` creates hundreds of
  timers and workflow tasks for what one `await` does.
- **Time zones.** "End of business day in Berlin" is calendar logic: compute the instant in an
  activity or in a deterministic helper with a fixed `ZoneId`, then sleep until it.
- **Deploys during long waits** are safe for the timer, but the code that runs after it is
  whatever is deployed when it fires. That is a versioning concern (module 1.4).
- **Time skipping hides real-time behaviour.** Run one smoke test with a short timer on a real
  server.

## Interview questions

1. [design] How does a workflow wait for days without holding a thread, and what survives a worker
   crash during the wait?

   *Answer.* The sleep is a command; the server persists the timer with its fire time and owns it.
   No worker holds anything. When it fires, the server schedules a workflow task and any worker
   continues the workflow, replaying if needed. The timer and the history survive any worker crash.

2. [core] Model "wait up to 30 days for the merchant's evidence, then accept the chargeback".

   *Answer.* `Workflow.await(Duration.ofDays(30), () -> evidenceReceived)` with evidence arriving
   as a signal that sets the field; branch on the result: represent, or accept the chargeback.

3. [core] Why should every wait in a business workflow have a deadline?

   *Answer.* Without one, a missing reply keeps the workflow open forever, holding state and
   blocking a business decision; at scale these become a silent backlog.

4. [core] How do you test a 30-day wait?

   *Answer.* With the test server's time skipping: the 30 days pass in milliseconds, and
   `env.sleep` moves the clock to points in between (send a signal on day 10). Plus one short-timer
   smoke test on a real server.

No interview source found asks about timers directly; the design article explains them as part of
what makes a workflow engine work.

## Lab

```bash
mvn -q test -Dtest=S07TimersTest
```

[`S07TimersTest`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/S07TimersTest.java):

- `sleepIsRecordedAsTimerStartedThenTimerFired`: reserve, sleep 24 h, release. Between the two
  activities the history has `TimerStarted` and `TimerFired`.
- `thirtyDayDeadlinePassesInMillisecondsOfRealTime`: no evidence; the 30-day timer wins. The test
  prints how far the test clock moved and how long it really took.
- `evidenceBeforeTheDeadlineWinsAndTheTimerNeverFires`: the signal arrives on day 10. The history
  has `TimerStarted` and `WorkflowExecutionSignaled`, and no `TimerFired`. Note that there is also no
  `TimerCanceled` event: do not write code or alerts that expect one for `await` timers.

Real timer, real server. Add two temporary files to `payment-disputes/src/main/java/com/posadskiy/orchestration/payment/refund/`:

```java
@WorkflowInterface
public interface CoolingOffWorkflow {
    @WorkflowMethod
    String run(String refundId);
}
```

```java
@WorkflowImpl(taskQueues = RefundWorkflowImpl.TASK_QUEUE)
public class CoolingOffWorkflowImpl
        implements CoolingOffWorkflow {

    private final RefundActivities activities =
        Workflow.newActivityStub(RefundActivities.class,
            ActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofSeconds(30))
                .build());

    @Override
    public String run(String refundId) {
        var r = new RefundRequest(refundId, "p-1", 1999, "EUR");
        activities.reserveFunds(r);
        Workflow.sleep(Duration.ofSeconds(60));
        activities.notifyCustomer(r, "cooling-off-over");
        return "released";
    }
}
```

The worker finds it through `@WorkflowImpl` and the package scan; no configuration change. Restart
the worker and run:

```bash
temporal workflow start --type CoolingOffWorkflow \
  --task-queue refund-task-queue --workflow-id cool-1 --input '"r-1"'
temporal workflow show --workflow-id cool-1 --follow
```

While it sleeps, stop the worker, wait 70 s, start it again. `TimerFired` is stamped about 60 s
after `TimerStarted`, and the workflow continues within a second of the worker returning. Delete the
two files afterwards.

## Exercises

1. Chargeback rules: the merchant has 10 days to say they will contest; if they do, 20 more days to
   upload evidence; if either deadline passes, accept the chargeback. Write the workflow with
   `await` and two signals, `confirmContest` and `evidenceReceived`.
2. Fix this:

   ```java
   Instant deadline = Instant.now().plus(Duration.ofDays(30));
   while (Instant.now().isBefore(deadline) && !evidence) {
       Workflow.sleep(Duration.ofHours(1));
   }
   ```

3. The merchant gets a reminder after 3 days of silence, but the deadline stays 30 days. Write it.

## Answers

Exercises:

1. `if (!Workflow.await(Duration.ofDays(10), () -> contesting)) return accept();` then
   `if (!Workflow.await(Duration.ofDays(20), () -> evidence)) return accept();` then represent.
   Only one timer is live at a time. Initialise the fields at declaration, not in `run()`: a signal
   can arrive before `run()` reaches them.
2. Two bugs: `Instant.now()` is non-deterministic, and the loop creates one timer per hour (720 of
   them). Replace it with `Workflow.await(Duration.ofDays(30), () -> evidence)`.
3. `if (!Workflow.await(Duration.ofDays(3), () -> evidence)) { activities.remind(); }` then
   `Workflow.await(Duration.ofDays(27), () -> evidence)`. If evidence arrives during the first wait,
   the second returns immediately and no reminder is sent.
