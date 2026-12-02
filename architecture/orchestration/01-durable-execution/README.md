# Module 1.1 — The durable execution model

Ten short sessions on how Temporal, and durable execution in general, keeps a multi-step money
process correct when processes die, calls fail and code changes. Each session explains the idea,
what happens under the hood and what goes wrong in production, then gives interview questions
with short answers, a lab and a few exercises. Lab and exercise answers are at the end.

It assumes you know transactions, queues and retries, and have not used a workflow engine.

## Sessions

1. [The problem: why a plain refund breaks](S01-the-problem.md)
2. [Workflow vs activity](S02-workflow-vs-activity.md)
3. [Event history](S03-event-history.md)
4. [Replay and determinism](S04-replay-and-determinism.md)
5. [Workers, task queues and a real crash](S05-workers-and-the-crash-lab.md)
6. [Activity failure, timeouts, idempotency](S06-activity-failure-and-idempotency.md)
7. [Durable timers](S07-timers.md)
8. [Signals, queries, updates](S08-signals-queries-updates.md)
9. [Child workflows and continue-as-new](S09-child-workflows-continue-as-new.md) (skim)
10. [Capstone](S10-capstone.md)

Do them in order; each builds on the previous one. Session 9 is a skim: read it, run its lab once.

## Labs

Test labs need no server: they run on Temporal's in-process test server. The lab of session N is
the test class `S0N...Test` in
[`payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/`](../payment-disputes/src/test/java/com/posadskiy/orchestration/payment/durableexecution/).
Run one with:

```bash
cd architecture/orchestration/payment-disputes
mvn -q test -Dtest=S04ReplayTest
```

The same folder holds a few shared pieces: `ThreeStepWorkflow` (the refund cut down to validate,
reserve, psp), `StepActivities` and `RecordingStepActivities` (activities that remember every
call), and `Histories` (prints a history as numbered lines, like `temporal workflow show`).

Sessions 2, 3 and 7 also use a real dev server. Session 5 has a script,
[scripts/crash-lab.sh](scripts/crash-lab.sh), that kills a real worker mid-activity.

How to use a lab: read the test, predict what it asserts or prints, run it. Where the prediction
was wrong, find out why before moving on.

## Setup

Java 25, Maven 3.9+, the Temporal CLI (`brew install temporal`). Check with `temporal --version`
and `mvn -q test` in `payment-disputes`.

Everything here was run against Temporal Java SDK 1.35.0, Spring Boot 4.0.1 and Temporal CLI 1.9.1
(dev server 1.32.0). Where a statement comes from the documentation and was not measured here, the
text says so.

## Where the interview questions come from

Each question is tagged:

- **[guide]** — the techinterview.org Temporal interview guide (2026), the only interview guide
  found. Its list of what gets asked does not cite sources.
- **[practice]** — prachub's Temporal practice set (Sep 2026). Written by its author, not taken
  from reported interviews, but specific and technically sound.
- **[design]** — hellointerview's Temporal deep dive, a system design article. It notes that
  design rounds rarely need Temporal internals, and some interviewers will not let you use Temporal
  at all, because the orchestration is the thing they want you to design.
- **[core]** — not in those sources. Basics any interviewer who probes workflow engines can ask;
  treat them as practice.

None of the sources covers child workflows, continue-as-new, queries or updates in depth.

## After the module

You can draw the history of a refund whose worker died inside the PSP call and explain what replay
does; say which code may run twice and which must be deterministic; choose signal, query or update
for an interaction; and answer the session 10 questions without notes.
