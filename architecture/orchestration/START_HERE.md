# Start here — Phase 1.1

## Module

**1.1 The durable execution model** (18 h, re-based) — follow the course in
[01-durable-execution/](01-durable-execution/README.md): ten two-hour sessions, each with lab,
exercises and checkpoint questions. Do S01–S08 and S10 in full; skim S09 (30 min). Start with
[Session 1](01-durable-execution/S01-the-problem.md).

## Restart gate — by Sun 13 Dec 2026

1. Install JDK 25: `brew install --cask temurin@25` (asks for your password), then check
   `java -version`. Maven and the Temporal CLI are already installed on this Mac.
2. `mvn -q test` passes in `payment-disputes`.
3. The crash lab (session 5, see Labs below) runs.
4. Push once and see the `payment-disputes` CI run go green on GitHub.

Phase 1 ends **7 Feb 2027** (50 h). Dates and hours: README.md overview.

## Run locally

```bash
cd architecture/orchestration/payment-disputes

# Tests and labs (no server required)
mvn -q test

# Dev server + worker in one command; UI on http://localhost:8233
./run-local.sh
```

Session 2 runs the server and the worker in two terminals on purpose, so you see each part; after
that, `run-local.sh` does both.

## What is already built

- `RefundWorkflow`: validate → reserve → PSP → ledger → notify.
- `RefundActivitiesImpl` with idempotent PSP mock (`pspByRefundId`).
- `RefundWorkflowTest` using `TestWorkflowEnvironment`.

## Labs

- One test class per session, named after it (`S01NaiveRefundTest` ... `S10CapstoneReferenceTest`),
  in `payment-disputes/src/test/java/.../durableexecution/`. No server needed:
  `mvn -q test -Dtest=S04ReplayTest`.
- Session 5 worker crash: `01-durable-execution/scripts/crash-lab.sh`, run from the repository root.
  It starts its own dev server.

## Final check (module 1.1)

You can explain workflow vs activity, draw replay after a crash, and pick signal vs query vs update for three scenarios — without notes.
