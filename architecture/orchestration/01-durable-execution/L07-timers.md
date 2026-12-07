# Lesson 7 — Durable timers

How do you wait 24 hours, or 30 days for evidence, without holding a thread? And what is the
pattern behind most business deadlines? Race an event against a timer.

## A wait is a command

Payments are full of waiting: a 24 h cooling-off period, a 30-day deadline for chargeback evidence,
a retry after a 15-minute outage, settlement on T+2. With `Thread.sleep`, the process holds a thread
for days, and the wait dies on the next deploy. With a cron job and a status column, you are
building an engine yourself.

In a workflow, `Workflow.sleep(Duration.ofHours(24))` is a command. The worker returns "start timer
24 h". The server records `TimerStarted` and owns the timer from then on. The workflow has nothing
to do, and the worker can drop it from memory. A million sleeping workflows cost storage, not CPU.
When the time comes, the server records `TimerFired` and schedules a workflow task. Whichever worker
takes it replays the code if needed, and continues after the `sleep` line. The timer survives
worker crashes, deploys, and workers being off for a week. If nobody polls when it fires, the task
waits in the queue.

On replay, `Workflow.sleep` returns at once when `TimerFired` is already in the history. This is the
same as an activity call that returns its recorded result.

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

`Workflow.await(timeout, condition)` blocks until the condition is true or the timeout passes. It
returns which one happened. The condition is checked again whenever workflow state may have
changed.

Here the event is a **signal**: a message that a client sends into a running workflow, such as "the
merchant uploaded evidence". It is a method annotated `@SignalMethod` on the workflow interface. The
client calls it on a workflow stub. The server records `WorkflowExecutionSignaled`. A worker runs
the method inside the workflow. The handler only sets a field (`evidence = true`), and the main
code reacts. Lesson 8 covers signals and the other message types.

Every business wait needs a deadline, and a defined action when the deadline passes. A wait without
one leaks: the workflow stays open forever when the other party never answers.

There are two clocks. Workflow time (`Workflow.currentTimeMillis()`) is deterministic, and
decisions use it. Wall time is not allowed in workflow code. Store a deadline as an instant in a
field (start + 30 days). Do not compute it again from "now".

## Under the hood

A timer is two records on the History shard, written in the same transaction as `TimerStarted`:

- a pending timer in mutable state: timer ID and fire time;
- a **timer task** in the shard's timer queue (`timer_tasks` in the SQL schema), ordered by fire
  time.

Each shard has a timer queue processor. It loads the tasks that are due in the next few seconds into
memory. When one is due, it checks that the pending timer still exists. A cancelled timer leaves
its task behind, and the processor skips it. Then it writes `TimerFired` and schedules a workflow
task, in one transaction. Firing is "at or after" the deadline: a worker still has to pick up the
workflow task. So do not use timers for sub-second precision.

`Workflow.await(timeout, condition)` is a timer plus a condition. The SDK issues a start-timer
command. Then, each time a workflow task delivers new events, it checks the condition again. If the
condition turns true first, the code continues and simply stops waiting on the timer. The Java SDK
sends no cancel command here, so the history has no `TimerCanceled` (the lab shows this). If the
workflow is still open when the timer fires, `TimerFired` is recorded and ignored. If the timer
fires first, `await` returns `false`. The condition must read only workflow state, so it gives the
same answer on replay.

In tests, the in-process test server keeps a virtual clock. When every workflow is blocked and no
activity runs, it jumps to the next timer. So thirty days pass in milliseconds. `env.sleep(Duration)`
moves the clock by hand. A real server waits real time. From scratch:

- a table `timers(fire_at, workflow_id, timer_id)` with an index on `fire_at`;
- a loop that claims due rows with `FOR UPDATE SKIP LOCKED`, so several processes can share the
  work;
- a fire step that is idempotent: check that the timer is still pending before you append the
  event. A crash after the append, before the row is removed, must not fire the timer twice.

## In production

- **Loops of sleeps grow the history.** A monthly statement loop
  (`while (true) { generate(); sleep(30 days); }`) is fine for years. The same loop every minute hits
  the history limit within weeks. Long-lived loops need continue-as-new (lesson 9: end the run and
  start a fresh one with the same ID and an empty history), or a Temporal Schedule, which starts a
  new workflow per tick (module 3.1).
- **Polling loops instead of one timer.** `while (!evidence) sleep(1 hour)` creates hundreds of
  timers and workflow tasks for what one `await` does.
- **Time zones.** "End of business day in Berlin" is calendar logic. Compute the instant in an
  activity, or in a deterministic helper with a fixed `ZoneId`. Then sleep until it.
- **Deploys during long waits** are safe for the timer. But the code that runs after it is whatever
  is deployed when it fires. This is a versioning concern (module 1.4).
- **Time skipping hides real-time behaviour.** Run one smoke test with a short timer on a real
  server.

## Interview questions

1. [design] How does a workflow wait for days without holding a thread, and what survives a worker
   crash during the wait?

   *Answer.* The sleep is a command. The server stores the timer with its fire time and owns it. No
   worker holds anything. When the timer fires, the server schedules a workflow task. Any worker
   continues the workflow, and replays if needed. The timer and the history survive any worker
   crash.

2. [core] Model "wait up to 30 days for the merchant's evidence, then accept the chargeback".

   *Answer.* `Workflow.await(Duration.ofDays(30), () -> evidenceReceived)`. The evidence arrives as
   a signal that sets the field. Branch on the result: represent, or accept the chargeback.

3. [core] Why should every wait in a business workflow have a deadline?

   *Answer.* Without one, a missing reply keeps the workflow open forever. It holds state and blocks
   a business decision. At scale, these become a silent backlog.

4. [core] How do you test a 30-day wait?

   *Answer.* With the test server's time skipping. The 30 days pass in milliseconds. `env.sleep`
   moves the clock to points in between, for example to send a signal on day 10. Plus one
   short-timer smoke test on a real server.

No interview source we found asks about timers directly. The design article explains them as part
of what makes a workflow engine work.

## Lab

```bash
mvn -q test -Dtest=L07TimersTest
```

[`L07TimersTest`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/L07TimersTest.java):

- `sleepIsRecordedAsTimerStartedThenTimerFired`: reserve, sleep 24 h, release. Between the two
  activities, the history has `TimerStarted` and `TimerFired`.
- `thirtyDayDeadlinePassesInMillisecondsOfRealTime`: no evidence, so the 30-day timer wins. The
  test prints how far the test clock moved, and how long it really took.
- `evidenceBeforeTheDeadlineWinsAndTheTimerNeverFires`: the signal arrives on day 10. The history
  has `TimerStarted` and `WorkflowExecutionSignaled`, and no `TimerFired`. Note that there is also
  no `TimerCanceled` event. Do not write code or alerts that expect one for `await` timers.

A real timer on a real server. Add two temporary files to
`payment-disputes/src/main/java/com/posadskiy/orchestration/payment/refund/`:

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

The worker finds it through `@WorkflowImpl` and the package scan. No configuration change. Restart
the worker and run:

```bash
temporal workflow start --type CoolingOffWorkflow \
  --task-queue refund-task-queue --workflow-id cool-1 --input '"r-1"'
temporal workflow show --workflow-id cool-1 --follow
```

While it sleeps, stop the worker. Wait 70 s, and start it again. `TimerFired` is stamped about 60 s
after `TimerStarted`. The workflow continues within a second of the worker coming back. Delete the
two files afterwards.

## Exercises

1. Chargeback rules. The merchant has 10 days to say they will contest. If they do, they have 20
   more days to upload evidence. If either deadline passes, accept the chargeback. Write the
   workflow with `await` and two signals, `confirmContest` and `evidenceReceived`.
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

1. `if (!Workflow.await(Duration.ofDays(10), () -> contesting)) return accept();`, then
   `if (!Workflow.await(Duration.ofDays(20), () -> evidence)) return accept();`, then represent.
   Only one timer is live at a time. Initialise the fields at declaration, not in `run()`: a signal
   can arrive before `run()` reaches them.
2. Two bugs. `Instant.now()` is non-deterministic. And the loop creates one timer per hour, 720 of
   them. Replace it with `Workflow.await(Duration.ofDays(30), () -> evidence)`.
3. `if (!Workflow.await(Duration.ofDays(3), () -> evidence)) { activities.remind(); }`, then
   `Workflow.await(Duration.ofDays(27), () -> evidence)`. If evidence arrives during the first
   wait, the second returns at once, and no reminder is sent. `await` waits for the condition to
   be true, not for a change, and checks it before blocking.
