# Session 4 — Replay and determinism

What a worker does with a history it has never seen, why that forces determinism on workflow code,
which code changes the SDK catches, and the one it silently lets through.

## Replay

Take the three-step workflow:

```java
public String run(String refundId) {
    activities.step("validate");
    activities.step("reserve");
    activities.step("psp");
    return "done:" + refundId;
}
```

The history says validate and reserve completed, psp was scheduled, and then the worker died. A new
worker gets the next workflow task with the full history and nothing in memory. It runs `run()`
from the first line. At `step("validate")` the SDK sees the history already has this activity
scheduled and completed, so it returns the recorded result immediately, with no call. Same for
reserve. At `step("psp")` the history has the request but no result, so the code blocks and waits
for it, exactly where the first worker was.

There are two phases and the code cannot tell them apart. While its calls match events already in
the history, results come from the history: no I/O, no side effects. At the first command that is
not in the history yet, execution is live and new commands go to the server.

So workflow code runs many times per execution; activities run once per attempt.

Replay from the first event is the expensive path. A worker keeps executions it has worked on in a
cache, and the server sends the next task of an execution to the same worker through a per-worker
"sticky" queue, with only the new events. Full replay happens when the cache is cold: after a
restart or deploy, after cache eviction, or when another worker takes over (session 5).

## The determinism contract

Given the same input and the same recorded results, the workflow must issue the same commands in
the same order. It does not have to produce the same log lines or local variables, only the same
command sequence.

What breaks it:

- Wall clock and randomness: `Instant.now()`, `System.currentTimeMillis()`, `UUID.randomUUID()`,
  `new Random()`. Use `Workflow.currentTimeMillis()`, `Workflow.randomUUID()`,
  `Workflow.newRandom()`, which record the value.
- I/O: HTTP, database, files, reading config or feature flags. Put it in an activity so the value
  is recorded.
- Threads and real waiting: `Thread.sleep`, `new Thread`, executors, `CompletableFuture`. Use
  `Workflow.sleep` (a durable timer, session 7) and `Async.function`, which runs a call in parallel
  and returns a `Promise`, the SDK's deterministic future (session 9).
- Iteration order that is not stable: issuing commands while iterating a `HashMap` or `HashSet`.
  Use sorted or insertion-ordered collections.
- Static mutable state shared between executions.
- Changing the code while executions are open. This is the one you will actually hit: every deploy
  that changes the command sequence. Module 1.4 is about it.

Fine: loops and branches over input and activity results, local computation, `Workflow.*` APIs,
`Workflow.getLogger()` (it does not repeat log lines during replay).

Java cannot enforce any of this at compile time. The TypeScript SDK runs workflows in a sandbox that
replaces the clock and randomness; the Python SDK has a partial sandbox; in Java it is discipline
plus replay tests.

## How the SDK detects a violation

During replay the SDK compares each command the code produces with the next event in the history.
If the code asks for something the history does not have at that position (a different activity
type, a timer instead of an activity, completion instead of a third step), it throws a
non-determinism error with code `TMPRL1100`, naming the event number and the command type. That is
enough to find the line without a debugger.

On a real server this does not fail the workflow by default. The workflow task fails and is retried
again and again, and the workflow sits stuck until you deploy code that matches its history. The
data is safe; the process is paused.

## The blind spot: arguments are not compared

The SDK compares command type and activity type, not arguments. Swap two calls of the same activity
type:

```java
activities.step("validate");
activities.step("psp");        // was "reserve"
activities.step("reserve");    // was "psp"
```

Replay passes. The recorded results are handed out in history order, so the `step("psp")` call gets
the result that belonged to reserve. The workflow continues with wrong data and nothing fails.

Two lessons. Give different operations different activity methods (`reserveFunds`,
`submitToPsp`); then a swap changes the activity type and is caught. The lab's generic
`step(String)` is the anti-pattern on purpose. And treat any reordering of calls as a breaking
change, even when replay passes.

## Under the hood

The Java SDK runs workflow code in a `DeterministicRunner`. Workflow threads are real Java threads,
but a global lock lets only one run at a time, and a thread gives the lock back only when it blocks
on an SDK primitive: `Promise.get()`, `Workflow.await`, `Workflow.sleep`. One workflow task is a
loop: apply the new events (each resolves a promise with its recorded result), then
`runUntilAllBlocked()`, then collect the commands the code produced. Because the scheduling order
is fixed and every wake-up comes from an event, the same history always drives the code through the
same path.

Matching is done by state machines (`WorkflowStateMachines`, one machine per command: activity,
timer, child, marker). Each command the code issues gets the next sequence position. While events
remain in the history, the SDK takes the next command-producing event and checks it against the
next command: same command type and same activity or timer identity, or `TMPRL1100`. After the
match, the result is routed by the event's ID, not by arguments. That is the blind spot at code
level: the third `ScheduleActivityTask` command is paired with the third `ActivityTaskScheduled`
event, whatever its input was. `Workflow.currentTimeMillis()` returns the time stored on the
workflow task being replayed, and `Workflow.randomUUID()` draws from a generator seeded
deterministically per run, which is how those calls stay stable.

`Workflow.getVersion("change-id", min, max)` is the escape hatch for deploys (module 1.4): on first
execution it records a `MarkerRecorded` event with the chosen version; on replay it reads the
marker, so old executions keep the old branch. To build replay yourself you need exactly this: an
event cursor, a coroutine or single-lock scheduler for the user code, and a compare-or-fail step on
every command the code emits.

## In production

- **Every deploy is a replay test you did not run.** A rolling deploy restarts workers, caches go
  cold, and every open execution is replayed against the new code. A change in command order strands
  all of them at once.
- **Replay tests in CI.** Export histories of real executions (`temporal workflow show --output
  json`), commit them, and replay them against new code on every build with `WorkflowReplayer`. It
  is the cheapest defence against deploy incidents. Module 1.4 builds it.
- **A fresh-run test proves nothing about running workflows.** New code passes all its unit tests
  and still breaks every execution started under the old code.
- **Not every change is breaking.** Changing an activity's implementation, a log line, or code
  after the last point any open execution has reached is safe. Changing the order, number or type
  of commands before that point is not.
- **Long histories make replay slow**, and replay happens after every deploy (session 9).

## Interview questions

1. [guide] Which values can workflow code not read directly, and why? (The guide names wall-clock
   time, random numbers and map iteration order.)

   *Answer.* Wall-clock time, randomness, iteration order of unordered collections, and any I/O. On
   replay they return different values, the code takes a different branch, and the commands no
   longer match the history. Use the `Workflow.*` equivalents or an activity, so the value is
   recorded.

2. [practice] A worker lost its memory after an activity completed. How does another worker
   continue without charging the customer again?

   *Answer.* It replays the workflow code from the history. The completed activity's result is
   served from the history, so the activity is not called again; the workflow continues from the
   first step that has no result.

3. [practice] Version A charges immediately. Version B waits one second, then charges. Both pass
   tests when started fresh. Is the deploy safe?

   *Answer.* No. Old executions that already charged have `ActivityTaskScheduled` (charge) where
   the new code issues a start-timer command: non-determinism error at that event. Guard the change
   with versioning (`Workflow.getVersion` in Java, `patched` in other SDKs) so old histories take
   the old path.

4. [practice] A teammate says that after a non-determinism error the workflow "starts over until it
   works". What actually happens?

   *Answer.* Nothing starts over. The workflow task fails and is retried while the workflow stays
   open and stuck at that point, with its history intact, until compatible code is deployed (or an
   operator resets or terminates it).

5. [core] What does the replayer compare, and what does it not compare?

   *Answer.* The type of each command and its identity (activity type, timer, child workflow)
   against the recorded events, in order. Not activity arguments, not the workflow's local state.

## Lab

```bash
mvn -q test -Dtest=S04ReplayTest
```

[`S04ReplayTest`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/S04ReplayTest.java)
runs the original `ThreeStepWorkflow` once and records its history, then replays it with
`WorkflowReplayer` (the SDK's "act like a fresh worker that gets this history") against one version
of the code per test. The changed versions are nested classes at the bottom, each with a comment
saying what changed. Predict pass or fail for each before running:

- `replayRerunsTheWorkflowCodeButNotTheActivities`: the original. A static counter in `run()`
  shows the code ran again; the activity call list shows no activity did.
- `replayFailsWhenTheCodeCallsADifferentActivity`: `audit` instead of `step` second.
- `replayFailsWhenAStepIsAppendedAfterTheRecordedEnd`: a fourth step.
- `replayFailsWhenTheFirstStepIsRemoved`: no validate.
- `replayFailsWhenATimerIsInserted`: a one-second sleep after validate.
- `replayDoesNotNoticeSwappedStepsAndHandsResultsToTheWrongCalls`: reserve and psp swapped.

Read the expected error messages in the test. The appended step is the surprise: even a step added
after the end breaks executions that already finished the old sequence, because their history says
"completed" where the new code says "schedule another activity". Executions that have not reached
that point would simply run the new step. Module 1.4 handles this with `Workflow.getVersion`.

Then break it: in `CallsADifferentActivity` change `audit` back to `step`. The test fails, because
replay no longer throws.

## Exercises

1. What is wrong with each line, and what is the fix?

   ```java
   String id = UUID.randomUUID().toString();       // a
   activities.submitToPsp(request, id);
   if (LocalTime.now().isBefore(LocalTime.of(17, 0)))  // b
       activities.notifyNow(request);
   for (String m : merchantsByRegion.keySet())      // c, a HashMap
       activities.settle(m);
   boolean eu = configClient.isEuMerchant(id);      // d, a REST call
   ```

2. Redesign `StepActivities` so the swap in the lab is caught by replay.
3. A deploy adds a fraud check activity between reserve and PSP. 2 000 refunds are open: some before
   reserve, some waiting on the PSP. What happens to each group?

## Answers

Exercises:

1. (a) Random ID differs on replay: use `Workflow.randomUUID()`, or derive it from the refund ID.
   (b) Wall clock: use `Workflow.currentTimeMillis()`, or decide in an activity. (c) Unstable order:
   iterate a sorted copy or a `TreeMap`/`LinkedHashMap`. (d) I/O in workflow code: make it an
   activity.
2. One method per operation: `validate`, `reserve`, `submitToPsp`. A swap then changes the activity
   type at that position and replay fails.
3. Refunds that have not reached reserve yet run the new code including the fraud check. Refunds
   past reserve replay into a command mismatch (the history has the PSP activity where the new code
   schedules the fraud check) and get stuck with a non-determinism error. Fix with
   `Workflow.getVersion`, so executions started before the change skip the check.
