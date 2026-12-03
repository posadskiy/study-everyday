# Lesson 4 — Replay and determinism

What does a worker do with a history it has never seen? Why does this force determinism on workflow
code? Which code changes does the SDK catch, and which one does it silently let through?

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

The history says: validate and reserve completed, psp was scheduled, and then the worker died. A
new worker gets the next workflow task with the full history and nothing in memory. It runs
`run()` from the first line. At `step("validate")`, the SDK sees that the history already has this
activity scheduled and completed. So it returns the recorded result at once, with no call. The
same happens for reserve. At `step("psp")`, the history has the request but no result. So the code
blocks and waits for it, exactly where the first worker was.

There are two phases, and the code cannot tell them apart:

- While its calls match events already in the history, results come from the history. No I/O, no
  side effects.
- At the first command that is not in the history yet, execution is live. New commands go to the
  server.

So workflow code runs many times per execution. Activities run once per attempt.

Replay from the first event is the expensive path. A worker keeps the executions it worked on in a
cache. The server sends the next task of an execution to the same worker, through a per-worker
"sticky" queue, with only the new events. A full replay happens when the cache is cold: after a
restart or a deploy, after cache eviction, or when another worker takes over (lesson 5).

## The determinism contract

Given the same input and the same recorded results, the workflow must issue the same commands in
the same order. It does not have to produce the same log lines or the same local variables. Only
the same command sequence.

What breaks it:

- **Wall clock and randomness:** `Instant.now()`, `System.currentTimeMillis()`,
  `UUID.randomUUID()`, `new Random()`. Use `Workflow.currentTimeMillis()`, `Workflow.randomUUID()`
  and `Workflow.newRandom()`. They record the value.
- **I/O:** HTTP, database, files, reading config or feature flags. Put it in an activity, so the
  value is recorded.
- **Threads and real waiting:** `Thread.sleep`, `new Thread`, executors, `CompletableFuture`. Use
  `Workflow.sleep`, a durable timer (lesson 7). Use `Async.function`, which runs a call in parallel
  and returns a `Promise`, the SDK's deterministic future (lesson 9).
- **Unstable iteration order:** issuing commands while you iterate a `HashMap` or a `HashSet`. Use
  sorted or insertion-ordered collections.
- **Static mutable state** shared between executions.
- **Changing the code while executions are open.** This is the one you will actually hit: every
  deploy that changes the command sequence. Module 1.4 is about it.

Fine: loops and branches over input and activity results, local computation, the `Workflow.*` APIs,
and `Workflow.getLogger()` (it does not repeat log lines during replay).

Java cannot enforce any of this at compile time. The TypeScript SDK runs workflows in a sandbox
that replaces the clock and randomness. The Python SDK has a partial sandbox. In Java, you have
discipline and replay tests.

## How the SDK detects a violation

During replay, the SDK compares each command the code produces with the next event in the history.
Say the code asks for something the history does not have at that position: a different activity
type, a timer instead of an activity, completion instead of a third step. Then it throws a
non-determinism error with code `TMPRL1100`. The error names the event number and the command type.
This is enough to find the line without a debugger.

On a real server, this does not fail the workflow by default. The workflow task fails and is
retried, again and again. The workflow sits stuck until you deploy code that matches its history.
The data is safe. The process is paused.

## The blind spot: arguments are not compared

The SDK compares the command type and the activity type. It does not compare arguments. Swap two
calls of the same activity type:

```java
activities.step("validate");
activities.step("psp");        // was "reserve"
activities.step("reserve");    // was "psp"
```

Replay passes. The recorded results are handed out in history order. So the `step("psp")` call gets
the result that belonged to reserve. The workflow continues with wrong data, and nothing fails.

Two lessons from this:

- Give different operations different activity methods (`reserveFunds`, `submitToPsp`). Then a swap
  changes the activity type, and replay catches it. The lab's generic `step(String)` is the
  anti-pattern on purpose.
- Treat any reordering of calls as a breaking change, even when replay passes.

## Under the hood

The Java SDK runs workflow code in a `DeterministicRunner`. Workflow threads are real Java threads.
But a global lock lets only one of them run at a time. A thread gives the lock back only when it
blocks on an SDK call: `Promise.get()`, `Workflow.sleep`, or an activity call waiting for its
result. One workflow task is a loop:

1. Apply the new events. Each one resolves a promise with its recorded result.
2. Call `runUntilAllBlocked()`: run the threads one by one until all of them are blocked again.
3. Collect the commands the code produced.

The scheduling order is fixed, and every wake-up comes from an event. So the same history always
drives the code through the same path.

Matching is done by `WorkflowStateMachines`, with one small state machine per command: one per
activity call, one per timer. There are two kinds of events. Some exist because the code issued a
command: `ActivityTaskScheduled`, `TimerStarted`. Others bring results from outside:
`ActivityTaskCompleted`, `TimerFired`. During replay, the SDK takes the next event of the first kind
and checks it against the next command the code issued. It must have the same command type and the
same activity type or timer. If not: `TMPRL1100`. The results are then delivered by event ID, not by
arguments. This is the blind spot at code level. The third `ScheduleActivityTask` command is paired
with the third `ActivityTaskScheduled` event, whatever its input was.

`Workflow.currentTimeMillis()` returns the time stored in the history for the workflow task being
replayed, so it is the same on every replay. `Workflow.randomUUID()` draws from a generator seeded
with a value fixed for the run, so it gives the same UUIDs in the same order. To build replay
yourself, you need exactly these parts:

- a cursor over the events;
- a coroutine or single-lock scheduler for the user code;
- a compare-or-fail step on every command the code emits;
- recorded values for time and randomness.

## In production

- **Every deploy is a replay test you did not run.** A rolling deploy restarts workers, and the
  caches go cold. Every open execution is replayed against the new code. A change in command order
  strands all of them at once.
- **Replay tests in CI.** Export the histories of real executions
  (`temporal workflow show --output json`) and commit them. On every build, replay them against the
  new code with `WorkflowReplayer`. This is the cheapest defence against deploy incidents. Module
  1.4 builds it.
- **A fresh-run test proves nothing about running workflows.** New code can pass all its unit tests
  and still break every execution started under the old code.
- **Not every change is breaking.** These are safe: changing an activity's implementation, a log
  line, or code after the last point any open execution has reached. Changing the order, number or
  type of commands before that point is not safe.
- **Long histories make replay slow**, and replay happens after every deploy (lesson 9).
- **Three ways to make a breaking change.** Patch the code with `Workflow.getVersion`: open
  executions keep the old path, new ones take the new path. Or pin each execution to the worker
  build it started on (worker versioning), and keep the old build running until its executions
  finish. Or start a new workflow type and let the old one drain. Module 1.4 covers all three.

## Interview questions

1. [guide] Which values can workflow code not read directly, and why? (The guide names wall-clock
   time, random numbers and map iteration order.)

   *Answer.* Wall-clock time, randomness, the iteration order of unordered collections, and any
   I/O. On replay they return different values. The code takes a different branch, and the commands
   no longer match the history. Use the `Workflow.*` equivalents or an activity, so the value is
   recorded.

2. [practice] A worker lost its memory after an activity completed. How does another worker
   continue without charging the customer again?

   *Answer.* It replays the workflow code from the history. The completed activity's result comes
   from the history, so the activity is not called again. The workflow continues from the first
   step that has no result.

3. [practice] Version A charges immediately. Version B waits one second, then charges. Both pass
   tests when started fresh. Is the deploy safe?

   *Answer.* No. Old executions that already charged have `ActivityTaskScheduled` (charge) at the
   position where the new code issues a start-timer command. This is a non-determinism error at
   that event. Guard the change with versioning (`Workflow.getVersion` in Java, `patched` in other
   SDKs), so old histories take the old path.

4. [practice] A teammate says that after a non-determinism error the workflow "starts over until it
   works". What actually happens?

   *Answer.* Nothing starts over. The workflow task fails and is retried. The workflow stays open
   and stuck at that point, with its history intact. This lasts until compatible code is deployed,
   or an operator resets or terminates it.

5. [core] What does the replayer compare, and what does it not compare?

   *Answer.* It compares the type of each command and its identity (activity type, timer, child
   workflow) with the recorded events, in order. It does not compare activity arguments or the
   workflow's local state.

## Lab

```bash
mvn -q test -Dtest=L04ReplayTest
```

[`L04ReplayTest`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/L04ReplayTest.java)
runs the original `ThreeStepWorkflow` once and records its history. Then it replays the history
with `WorkflowReplayer`: the SDK's "act like a fresh worker that gets this history". Each test uses
one version of the code. The changed versions are nested classes at the bottom, each with a comment
that says what changed. Predict pass or fail for each before you run:

- `replayRerunsTheWorkflowCodeButNotTheActivities`: the original. A static counter in `run()`
  shows that the code ran again. The list of activity calls shows that no activity did.
- `replayFailsWhenTheCodeCallsADifferentActivity`: `audit` instead of `step` as the second call.
- `replayFailsWhenAStepIsAppendedAfterTheRecordedEnd`: a fourth step.
- `replayFailsWhenTheFirstStepIsRemoved`: no validate.
- `replayFailsWhenATimerIsInserted`: a one-second sleep after validate.
- `replayDoesNotNoticeSwappedStepsAndHandsResultsToTheWrongCalls`: reserve and psp swapped.

Read the expected error messages in the test. The appended step is the surprise. Even a step added
after the end breaks executions that already finished the old sequence. Their history says
"completed", where the new code says "schedule another activity". Executions that have not reached
that point would simply run the new step. Module 1.4 handles this with `Workflow.getVersion`.

Then break it. In `CallsADifferentActivity`, change `audit` back to `step`. The test fails, because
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

2. Redesign `StepActivities` so that replay catches the swap from the lab.
3. A deploy adds a fraud check activity between reserve and PSP. 2 000 refunds are open. Some are
   before reserve, some wait on the PSP. What happens to each group?

## Answers

Exercises:

1. Fixes:
   - (a) A random ID differs on replay. Use `Workflow.randomUUID()`, or derive the ID from the
     refund ID.
   - (b) Wall clock. Use `Workflow.currentTimeMillis()`, or decide in an activity.
   - (c) A `HashMap` itself is fine; its iteration order is not stable across JVM versions or
     map builds. Iterate a sorted copy, a `TreeMap`, or a `LinkedHashMap` filled in a fixed order.
   - (d) I/O in workflow code. Make it an activity.
2. One method per operation: `validate`, `reserve`, `submitToPsp`. A swap then changes the activity
   type at that position, and replay fails.
3. Refunds that have not reached reserve yet run the new code, with the fraud check. Refunds past
   reserve replay into a command mismatch: the history has the PSP activity where the new code
   schedules the fraud check. They get stuck with a non-determinism error. Fix it with
   `Workflow.getVersion`, so executions started before the change skip the check.
