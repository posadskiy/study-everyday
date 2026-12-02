# payment-disputes-orchestration

[![payment-disputes](https://github.com/posadskiy/study-everyday/actions/workflows/payment-disputes.yml/badge.svg)](https://github.com/posadskiy/study-everyday/actions/workflows/payment-disputes.yml)

Payment refunds and disputes as durable workflows: correct under crashes, retries, timeouts and
redeploys, with AI agent steps bounded by code and human review (later phases).

## Run it

```bash
# All tests and labs — no Temporal server needed (in-process test server)
mvn -q test

# The stack: Temporal dev server (UI on http://localhost:8233), then the worker in a second terminal
temporal server start-dev
mvn -q spring-boot:run
```

Needs Java 25, Maven 3.9+ and, for the stack, the Temporal CLI (`brew install temporal`).
CI runs `mvn test` on every push that touches this module.

## What is here

| Phase | State | What |
|---|---|---|
| 1. Correctness in an engine | In progress — module 1.1 | `RefundWorkflow`: validate → reserve → PSP → ledger → notify; idempotent PSP mock; labs in `src/test/.../durableexecution/` (`S01…` to `S10…`, one per session) |
| 2. Agent and human steps | — | Dispute workflow, evidence agent, review queue, eval gate |
| 3. Production | — | Kafka triggers, dashboard, versioned deploys, BPMN drawing and ADR |

Parent docs: [../README.md](../README.md) (learning guide), [../START_HERE.md](../START_HERE.md),
[../HANDOFF.md](../HANDOFF.md).
