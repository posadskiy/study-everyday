# Lesson 9 — Child workflows and continue-as-new (skim)

Two tools for two pressures. A child workflow gives a sub-process its own execution, history and
lifecycle. Continue-as-new keeps the history of one long-running workflow small. Read this lesson
and run the lab once.

## Child workflows

A child workflow is a separate execution that a parent starts. It has its own workflow ID, its own
history, and its own timeouts and retries. The parent's history records only that the child started,
and its result.

```java
List<Promise<String>> pending = new ArrayList<>();
for (int i = 0; i < count; i++) {
    EvidenceItemWorkflow child = Workflow.newChildWorkflowStub(
        EvidenceItemWorkflow.class,
        ChildWorkflowOptions.newBuilder()
            .setWorkflowId("evidence-item-" + i).build());
    pending.add(Async.function(child::collect, i));
}
Promise.allOf(pending).get();
```

`Async.function` starts the call without waiting, and returns a `Promise`, the SDK's deterministic
future. `Promise.allOf(...).get()` waits for all of them. This is fan-out/fan-in. It is safe on
replay, which `CompletableFuture` is not.

When to use what:

- an **activity** for one action with a side effect;
- a **child workflow** for a process with its own steps, waits and messages, which operators would
  look up by its own ID; or to keep the parent's history small;
- **plain workflow code** for decisions and small sub-flows.

What a child gives you, and what it costs:

- **A deterministic ID makes the start idempotent.** The server rejects a second running workflow
  with the same ID. Derive child IDs from the business object, never at random. A replay or retry
  of the parent must produce the same ID.
- **The parent close policy** decides what happens to a running child when the parent ends:
  `TERMINATE` (the default), `REQUEST_CANCEL` or `ABANDON`. A child in the middle of moving money
  should usually be cancelled gracefully or left to finish, not terminated.
- **Failure propagation.** A failed child shows up in the parent as `ChildWorkflowFailure`. The
  parent can catch it.
- **Cost.** More executions to store and operate. Do not create a child per trivial step.

## Continue-as-new

`Workflow.continueAsNew(args)` ends the current run and starts a new run of the same workflow type.
The new run has the same workflow ID, a new run ID and an empty history. Only the arguments carry
over. Field state, timers and the history do not.

```java
int end = Math.min(from + BATCH, total);
for (int i = from; i < end; i++) activities.step("payout-" + i);
if (end < total) Workflow.continueAsNew(end, total);
return "all " + total + " payouts done";
```

Use it:

- for a batch over an unbounded number of items;
- for an entity workflow that lives for years, such as a merchant's monthly cycle;
- when `Workflow.getInfo().isContinueAsNewSuggested()` turns true. The server sets it as the
  history grows large.

Carry a small state object (a cursor, counters), not lists. It is stored in the first event of the
next run.

## Under the hood

A child start is a chain across shards, not one transaction. The parent and the child have
different workflow IDs, so they usually live on different shards, owned by different hosts. It
works like the outbox from lesson 2:

1. The parent's command records `StartChildWorkflowExecutionInitiated`, together with an outbox
   record "start this child" on the parent's shard.
2. A background processor reads the record and calls the child's shard to create the execution. The
   call carries the child's workflow ID and a request ID, so a repeated call after a crash does not
   create a second child.
3. The parent records `ChildWorkflowExecutionStarted`.
4. When the child closes, its shard sends a similar record back. The parent records
   `ChildWorkflowExecutionCompleted` (or `Failed`) and gets a workflow task.

The parent close policy works the same way: a record is processed when the parent closes. In the
SDK, `Async.function` starts a new workflow thread. `Promise.allOf(...).get()` blocks the parent's
thread until every child result event has resolved its promise.

Continue-as-new is atomic, because both runs share a workflow ID, and so a shard. One transaction
does three things. It closes the current run with `WorkflowExecutionContinuedAsNew`. It creates the
new run, with its arguments in `WorkflowExecutionStarted`. And it updates `current_executions`, the
table that maps a workflow ID to its current run ID. Clients that address the workflow by ID read
this table. So signals and queries reach the new run.

History checks the size and event count of every execution on each write. The documented limits: a
warning at about 10 K events or 10 MB, and a hard limit at about 50 K events or 50 MB. A workflow
that crosses the hard limit is terminated. Before that, the server sets `suggest_continue_as_new` on
the workflow task. This is what `isContinueAsNewSuggested()` reads. Long before any limit, replay
gets slow, and every deploy replays every open execution.

## In production

- Random child IDs create duplicate children after a replay or retry.
- Fanning out 50 000 children from one parent puts 50 000 starts and results into the parent's
  history. Fan out in waves, or through a tree of children, each with its own batch.
- If you forget to pass state into `continueAsNew`, the new run starts from zero.
- Continuing as new while a signal or update handler still runs loses that handler. Wait for
  `Workflow.isEveryHandlerFinished()` first.
- A client stub bound to an old run ID points at a closed run. `getResult` follows the chain.
  Signals and describe without a run ID go to the latest run.

## Interview questions

None of the interview sources covers this topic. Practice questions:

1. [core] Child workflow or activity: what does a child have that an activity does not?

   *Answer.* Its own ID, history, retries and timeouts. And workflow logic: waits, timers, messages,
   its own children. An activity is one action with a result.

2. [core] Why must child workflow IDs be deterministic?

   *Answer.* The parent's code is replayed and retried. Random IDs would start duplicates. A
   deterministic ID makes the start idempotent.

3. [core] What survives continue-as-new, and what does not?

   *Answer.* The workflow ID and the arguments you pass survive. The history, field state, timers
   and running handlers do not.

4. [core] A payout batch has 2 million items. How do you structure it?

   *Answer.* A parent fans out to children in waves. Each child handles a range of items and
   continues-as-new every few hundred items. State is cursors, not item lists. IDs are derived from
   the batch and the range.

## Lab

```bash
mvn -q test -Dtest=L09ChildWorkflowsAndContinueAsNewTest
```

[`L09ChildWorkflowsAndContinueAsNewTest`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/L09ChildWorkflowsAndContinueAsNewTest.java):

- `parentFansOutToChildrenThatEachHaveTheirOwnHistory`: three evidence children run in parallel.
  The parent records three child starts. `evidence-item-1` has its own complete history.
- `continueAsNewSplitsALongJobIntoRunsWithShortHistories`: 11 payouts, 3 per run, so 4 runs. The
  first run's history holds only its own 3 payouts, not all 11, and ends with
  `WorkflowExecutionContinuedAsNew`.
  `getResult` follows the chain to the last run, which has a different run ID.
