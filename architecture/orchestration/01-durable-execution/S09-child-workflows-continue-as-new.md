# Session 9 — Child workflows and continue-as-new (skim)

Two tools for two pressures. Child workflows give a sub-process its own execution, history and
lifecycle. Continue-as-new keeps one long-running workflow's history bounded. Read it, run the lab
once.

## Child workflows

A child workflow is a separate execution started by a parent: its own workflow ID, its own history,
its own timeouts and retries. The parent's history records only that the child started and its
result.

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

`Async.function` starts the call without waiting and returns a `Promise`, the SDK's deterministic
future; `Promise.allOf(...).get()` waits for all of them. This is fan-out/fan-in, and it is
replay-safe in a way `CompletableFuture` is not.

When to use what: an **activity** for one side-effecting action; a **child workflow** for a process
with its own steps, waits and messages that operators would look up by its own ID, or to keep the
parent's history small; **plain workflow code** for decisions and small sub-flows.

What a child gives and costs:

- **A deterministic ID makes the start idempotent.** The server rejects a second running workflow
  with the same ID. Derive child IDs from the business object, never random: a replay or retry of
  the parent must produce the same ID.
- **Parent close policy** decides what happens to a running child when the parent ends: `TERMINATE`
  (the default), `REQUEST_CANCEL` or `ABANDON`. A child in the middle of moving money should usually
  be cancelled gracefully or left to finish, not terminated.
- **Failure propagation**: a failed child surfaces in the parent as `ChildWorkflowFailure`, which
  the parent can catch.
- **Cost**: more executions to store and operate. Not a child per trivial step.

## Continue-as-new

`Workflow.continueAsNew(args)` ends the current run and starts a new run of the same workflow type
with the same workflow ID, a new run ID and an empty history. Only the arguments carry over; field
state, timers and the history do not.

```java
int end = Math.min(from + BATCH, total);
for (int i = from; i < end; i++) activities.step("payout-" + i);
if (end < total) Workflow.continueAsNew(end, total);
return "all " + total + " payouts done";
```

Use it for a batch over unbounded items, for an entity workflow that lives for years (a merchant's
monthly cycle), and when `Workflow.getInfo().isContinueAsNewSuggested()` turns true, which the
server sets as the history grows large. Carry a small state object (cursor, counters), not lists;
it is stored in the next run's first event.

## Under the hood

A child start is a chain across shards, not one transaction. The parent's command records
`StartChildWorkflowExecutionInitiated` together with a transfer task on the parent's shard. The
transfer processor calls the child's shard to create the execution, with the child's workflow ID
and a request ID, so a repeated call after a crash does not create a second child. The parent then
records `ChildWorkflowExecutionStarted`. When the child closes, its shard sends a similar task back,
and the parent records `ChildWorkflowExecutionCompleted` (or `Failed`) and gets a workflow task.
The parent close policy is applied the same way, by a task that runs when the parent closes. In the
SDK, `Async.function` starts a new workflow thread in the deterministic runner, and
`Promise.allOf(...).get()` parks the parent's thread until every child result event has resolved
its promise.

Continue-as-new is atomic because both runs share a workflow ID and so a shard. One transaction
closes the current run with `WorkflowExecutionContinuedAsNew`, creates the new run with its
arguments in `WorkflowExecutionStarted`, and moves the `current_executions` pointer for that
workflow ID to the new run ID. Clients that address the workflow by ID follow the pointer, so
signals and queries reach the new run.

History checks the size and event count of every execution on each write. The limits are documented
as a warning at about 10 K events or 10 MB and a hard limit at about 50 K events or 50 MB; a workflow
that crosses the hard limit is terminated. Before that, the server sets `suggest_continue_as_new` on
the workflow task, which is what `isContinueAsNewSuggested()` reads. Long before any limit, replay
gets slow, and every deploy replays every open execution.

## In production

- Random child IDs create duplicate children after a replay or retry.
- Fanning out 50 000 children from one parent puts 50 000 starts and results into the parent's
  history. Fan out in waves, or through a tree of children, each with its own batch.
- Forgetting to pass state into `continueAsNew`: the new run starts from zero.
- Continuing as new while a signal or update handler is still running loses it. Wait for
  `Workflow.isEveryHandlerFinished()` first.
- A client stub bound to an old run ID points at a closed run. `getResult` follows the chain;
  signals and describe without a run ID go to the latest run.

## Interview questions

None of the interview sources covers this topic. Practice questions:

1. [core] Child workflow or activity: what does a child have that an activity does not?

   *Answer.* Its own ID, history, retries and timeouts, and workflow logic: waits, timers,
   messages, its own children. An activity is one action with a result.

2. [core] Why must child workflow IDs be deterministic?

   *Answer.* The parent's code is replayed and retried; random IDs would start duplicates. A
   deterministic ID makes the start idempotent.

3. [core] What survives continue-as-new, and what does not?

   *Answer.* The workflow ID and the arguments passed. Not the history, field state, timers or
   pending handlers.

4. [core] A payout batch has 2 million items. How do you structure it?

   *Answer.* A parent that fans out to children in waves, each child handling a range of items and
   continuing-as-new every few hundred items, with cursors (not item lists) as state, and IDs
   derived from the batch and range.

## Lab

```bash
mvn -q test -Dtest=S09ChildWorkflowsAndContinueAsNewTest
```

[`S09ChildWorkflowsAndContinueAsNewTest`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/S09ChildWorkflowsAndContinueAsNewTest.java):

- `parentFansOutToChildrenThatEachHaveTheirOwnHistory`: three evidence children run in parallel;
  the parent records three child starts; `evidence-item-1` has its own complete history.
- `continueAsNewSplitsALongJobIntoRunsWithShortHistories`: eight payouts, three per run. The first
  run's history holds only its three payouts and ends with `WorkflowExecutionContinuedAsNew`;
  `getResult` follows the chain to the last run, which has a different run ID.
