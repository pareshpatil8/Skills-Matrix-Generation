#!/usr/bin/env bash
# Usage: scripts/gate.sh <task>. Runs the full quality gate on the committed HEAD and records the result.
# Hardened per R0: environment overrides are removed, skip switches are forced off, and skip messages fail the gate.
set -euo pipefail
task="${1:?usage: gate.sh <task>}"
cd "$(git rev-parse --show-toplevel)"
unset MAVEN_ARGS MAVEN_OPTS MAVEN_CONFIG
[ ! -e .mvn/maven.config ] && [ ! -e .mvn/jvm.config ] || { echo "GATE REFUSED: .mvn config overrides are not allowed"; exit 1; }
if [ -n "$(git status --porcelain -- . ':!docs/execution')" ]; then
  echo "GATE REFUSED: commit code changes first (gate must bind to a commit)"; exit 1
fi
sha="$(git rev-parse HEAD)"
log="docs/execution/reports/${task}-gate.log"
force="-Dpit.skip=false -Djacoco.skip=false -DskipTests=false -Dmaven.test.skip=false -Dmaven.test.failure.ignore=false -Denforcer.skip=false -Djacoco.haltOnFailure=true"
fail() { echo "GATE FAIL ${sha}" > "docs/execution/reports/${task}-gate.txt"; echo "GATE FAIL: $1"; tail -30 "$log"; exit 1; }
mvn -B $force verify > "$log" 2>&1 || fail "maven verify"
! grep -qE 'Skipping JaCoCo execution|Skipping [Pp][Ii][Tt]|no tests or no production code|Tests are skipped' "$log" || fail "a gate step was skipped"
for m in $(find . -path ./node_modules -prune -o -path '*/src/main/java' -type d -print | sed 's#/src/main/java##'); do
  [ -f "$m/target/pit-reports/mutations.xml" ] && [ -f "$m/target/site/jacoco/jacoco.xml" ] || fail "missing coverage/mutation report in $m"
done
if [ -f frontend/package.json ]; then (cd frontend && npm run -s gate) >> "$log" 2>&1 || fail "frontend gate"; fi
echo "GATE PASS ${sha}" > "docs/execution/reports/${task}-gate.txt"; echo "GATE PASS ${sha}"
