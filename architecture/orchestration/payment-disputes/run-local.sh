#!/usr/bin/env bash
# One command to run the stack locally: Temporal dev server (if not already running) + the worker.
# Web UI: http://localhost:8233. Ctrl+C stops the worker and the dev server this script started.
#
# Needs: Java 25, Maven, Temporal CLI (brew install temporal).
# Start a refund from another terminal, for example:
#   temporal workflow start --task-queue refund-task-queue --type RefundWorkflow \
#     --workflow-id refund-demo-1 --input '{"refundId":"r-1","paymentId":"p-1","amountMinor":1500,"currency":"EUR"}'
# (Session 2 of the course walks through this step by step.)
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")"

for tool in java mvn temporal; do
  command -v "$tool" >/dev/null || { echo "missing tool: $tool (see ../START_HERE.md)" >&2; exit 1; }
done

SERVER_PID=""
cleanup() { [ -n "$SERVER_PID" ] && kill "$SERVER_PID" 2>/dev/null || true; }
trap cleanup EXIT

if (exec 3<>/dev/tcp/127.0.0.1/7233) 2>/dev/null; then
  echo ">>> Temporal already listening on 7233 - reusing it"
else
  echo ">>> starting Temporal dev server (UI on http://localhost:8233)"
  mkdir -p target
  temporal server start-dev --log-level warn >target/temporal-dev.log 2>&1 &
  SERVER_PID=$!
  for _ in $(seq 1 30); do
    (exec 3<>/dev/tcp/127.0.0.1/7233) 2>/dev/null && break
    sleep 1
  done
fi

echo ">>> starting worker"
mvn -q spring-boot:run
