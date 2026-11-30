#!/usr/bin/env bash
# Usage: scripts/gate.sh <task>. Runs the full quality gate on the committed HEAD and records the result.
set -euo pipefail
task="${1:?usage: gate.sh <task>}"
cd "$(git rev-parse --show-toplevel)"
if [ -n "$(git status --porcelain -- . ':!docs/execution')" ]; then
  echo "GATE REFUSED: commit code changes first (gate must bind to a commit)"; exit 1
fi
sha="$(git rev-parse HEAD)"
log="docs/execution/reports/${task}-gate.log"
if mvn -B verify > "$log" 2>&1 && { [ ! -f frontend/package.json ] || (cd frontend && npm run -s gate) >> "$log" 2>&1; }; then
  echo "GATE PASS ${sha}" > "docs/execution/reports/${task}-gate.txt"; echo "GATE PASS ${sha}"
else
  echo "GATE FAIL ${sha}" > "docs/execution/reports/${task}-gate.txt"; tail -30 "$log"; exit 1
fi
