# Handoff — orchestration track implementation

Use this file to **continue in a new Cursor chat** opened on the `study-everyday` repo.

## What this is

Implementation of the **230 h learning plan** (re-based 30 Nov 2026 from 320 h) from the
`personal-career` repo:

- **Track:** engine-neutral orchestration engineer, **payments** as domain.
- **Pitch:** payment processes that cannot lose money or skip approval — including bounded AI agent steps (later phases).
- **Full plan with topic explanations:** [README.md](README.md) in this folder. The original plan
  is `docs/career/job/learning-plan.md` in `posadskiy/personal-career`.

## Decisions already made (career chat, Oct 2026)

| Topic | Decision |
|---|---|
| Employer | Not Camunda-specific — skills apply to banks, PSPs, Temporal/Camunda/Conductor customers |
| Engine for Phase 1 | **Temporal Java SDK** (open source, local dev server) |
| Portfolio repo name | `payment-disputes-orchestration` → Maven module `architecture/orchestration/payment-disputes` |
| Java stack | study-everyday defaults: **Java 25**, Spring Boot **4.0.1** |
| Time budget | 8 h/week, 30 Nov 2026 → 11 Jul 2027 (re-based); warm-up applications from May 2027 |
| Re-base, 30 Nov 2026 | BPMN cut to literacy + ADR; 1.5 merged into 1.1–1.4; restart gate by 13 Dec; no new course material until the learner has finished 1.1 |

## Where code lives

```
architecture/orchestration/
  README.md           ← learning guide: every topic explained, final checks
  01-durable-execution/ ← full 20 h course for module 1.1 (10 sessions + crash-lab script)
  HANDOFF.md          ← this file
  START_HERE.md       ← current module + commands
  payment-disputes/   ← Spring Boot + Temporal (Phase 1.1 started)
```

## Current status

| Module | State | Next |
|---|---|---|
| **1.1 Durable execution model** | **Course written** — [01-durable-execution/](01-durable-execution/README.md), labs in `durableexecution/` (one `S0N…Test` per session), `crash-lab.sh` | Learner works through S01–S08 and S10 (S09 skim). Write 1.2 only after the 1.1 final check passes |
| 1.2 Failure semantics | Not started | Fault-injecting PSP mock, unknown-outcome lookup, late-webhook case, retry tuning, time-skipping tests |
| 1.3 Sagas / ledger | Not started | Compensation path, append-only ledger, partial refunds under a lock, ledger invariant tests, reconciliation check |
| 1.4 Determinism / versioning | Not started | `getVersion` exercise, replay tests |
| 1.5 Workflow testing | Merged into 1.1–1.4 | — |

## Prompt for a new agent chat

Copy into the first message:

```
Continue the orchestration career track in study-everyday.
Read architecture/orchestration/HANDOFF.md, START_HERE.md and README.md.
Follow README.md module by module (current: 1.1 final check).
Do not re-plan the track — implement and teach module by module.
```

## Constraints (unchanged)

- JVM career track; remote from Ljubljana; €85k floor; permit until mid-2027 (see personal-career).
- Production credit: Pronet agent platform as durable workflow + approval (at work, counted as evidence, not in the 230 h).

## History transferred from personal-career chat

1. Chose **Track A** — orchestration, payments domain (not agentic-checkout-as-title).
2. Rewrote `positions.md` engine-neutral; pay and employer types global.
3. Wrote detailed `learning-plan.md` (four advisers: market, evidence, AI teacher, JVM tutor).
4. User asked to **implement in study-everyday** and continue in a **new chat** there.
