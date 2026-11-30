#!/usr/bin/env bash
# Usage: scripts/gate.sh <task> [<task>...]. One run records the result for each listed task. Runs the full quality gate on the committed HEAD and records the result.
# Hardened per R0: env overrides removed, skip switches forced off, clean build, fresh JaCoCo+PIT report required per code module.
set -euo pipefail
[ $# -ge 1 ] || { echo "usage: gate.sh <task> [<task>...]"; exit 1; }
tasks=("$@"); task="$1"
cd "$(git rev-parse --show-toplevel)"
unset MAVEN_ARGS MAVEN_OPTS MAVEN_CONFIG
export MAVEN_SKIP_RC=1  # ignore ~/.mavenrc and /etc/mavenrc (R0 re-review Sev2)
[ ! -e .mvn/maven.config ] && [ ! -e .mvn/jvm.config ] || { echo "GATE REFUSED: .mvn config overrides are not allowed"; exit 1; }
if [ -n "$(git status --porcelain -- . ':!docs/execution')" ]; then
  echo "GATE REFUSED: commit code changes first (gate must bind to a commit)"; exit 1
fi
sha="$(git rev-parse HEAD)"
log="docs/execution/reports/${task}-gate.log"
force="-Dpit.skip=false -Djacoco.skip=false -DskipTests=false -Dmaven.test.skip=false -Dmaven.test.failure.ignore=false -Denforcer.skip=false -Djacoco.haltOnFailure=true -Dgate.coverage=1.00 -Dgate.mutation=100"
fail() { for t in "${tasks[@]}"; do echo "GATE FAIL ${sha}" > "docs/execution/reports/${t}-gate.txt"; done; echo "GATE FAIL: $1"; tail -30 "$log"; exit 1; }
# clean: no stale reports can satisfy the per-module check below
mvn -B $force clean verify > "$log" 2>&1 || fail "maven verify"
for m in $(find . \( -path ./node_modules -o -path ./.worktrees -o -path ./frontend \) -prune -o -path '*/src/main/java' -type d -print | sed 's#/src/main/java##'); do
  [ -f "$m/target/pit-reports/mutations.xml" ] && [ -f "$m/target/site/jacoco/jacoco.xml" ] || fail "missing coverage/mutation report in $m"
done
if [ -f frontend/package.json ]; then (cd frontend && npm run -s gate) >> "$log" 2>&1 || fail "frontend gate"; fi
lsha="$(sha256sum "$log" | cut -d' ' -f1)"  # taskctl complete recomputes this (T32)
for t in "${tasks[@]}"; do [ "$t" = "$task" ] || cp "$log" "docs/execution/reports/${t}-gate.log"; printf 'GATE PASS %s\nLOG-SHA256 %s\n' "$sha" "$lsha" > "docs/execution/reports/${t}-gate.txt"; done; echo "GATE PASS ${sha} (${tasks[*]})"
