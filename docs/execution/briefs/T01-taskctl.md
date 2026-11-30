# Brief T01-taskctl — Task-graph CLI (owner: agent-c)

Parent: T01 (P0). Branch: work on the current branch. Apply Ponytail `full` (`.claude/skills/ponytail/SKILL.md`).

## Goal
Java 21 CLI `taskctl` in Maven module `tools/taskctl` (child of root `pom.xml`, which already enforces JaCoCo 100% line+branch and PIT 100% mutation/test strength; do not weaken or override the gates). It reads/writes `docs/execution/task-graph.yaml` (see the file for the schema). Dependency allowed: `org.yaml:snakeyaml` (version from the Spring Boot BOM, no explicit version) + JUnit Jupiter for tests. No other dependencies.

Build a runnable jar (`maven-jar-plugin` manifest `Main-Class`, plus snakeyaml shaded or use `maven-shade-plugin`), and a wrapper script `scripts/taskctl` (bash: `java -jar tools/taskctl/target/taskctl.jar "$@"`, building it with `mvn -q -pl tools/taskctl -DskipTests package` if missing; keep it tiny).

## Model
- Nodes: `phases` (id,title), `gates` (id,title,status OPEN|RESOLVED), `tasks` (fields as in the file). `depends_on` may reference tasks or gates. `parent` must be a phase id.
- Task statuses: BLOCKED, READY, RUNNING, TESTING, REVIEW, FIXING, DONE, RECOVERING, FAILED, DEFERRED_WITH_REASON, CANCELLED, EXTERNAL_WAIT.
- "Satisfied" dependency = task DONE, or gate RESOLVED.
- Remaining effort for CPM = 0 when DONE/CANCELLED/DEFERRED_WITH_REASON, else `effort`.

## Commands (file path default `docs/execution/task-graph.yaml`, override with `--file <path>`; exit 0 ok, 1 validation/usage error)
1. `validate` — unique ids across phases/gates/tasks; parent exists; deps exist; no cycles (report the cycle); valid statuses; effort >= 0. Prints `OK` or each error.
2. `critical-path` — CPM over remaining effort: print total remaining points, the critical chain (zero float, in topological order), and float per non-critical open task.
3. `next` — promote every BLOCKED task whose deps are all satisfied to READY (external tasks go to EXTERNAL_WAIT instead); save; print READY tasks sorted by float asc then id.
4. `claim <task> <owner> [--branch b] [--base sha]` — only READY → RUNNING; sets owner, branch, base_commit, `lease_expires_at = now + 30 min` (ISO-8601 UTC).
5. `heartbeat <task>` — lease = now + 30 min; only for RUNNING/TESTING/FIXING.
6. `status <task> <STATUS>` — set status; refuse DONE (must use complete); refuse unknown.
7. `complete <task> <sha>` — refuse unless file `docs/execution/reports/<task>-gate.txt` exists and its first line is exactly `GATE PASS <sha>`, AND git confirms the commit exists (`git cat-file -e <sha>^{commit}`). Then status DONE, head_commit = sha, clear lease.
8. `add-child <parent> <title> <effort> [--deps a,b]` — new id = next free `T<n>` above the highest numeric T id (e.g. T31); status BLOCKED; then validate (refuse and do not save if invalid).
9. `recover` — every RUNNING/TESTING/FIXING task with lease expired (or null) → RECOVERING, increment retry_count; print them.
10. `report` — counts by status, critical path total + chain, READY list, EXTERNAL_WAIT list, RECOVERING/FAILED list. Max ~25 lines.

Every mutating command validates before saving and never saves an invalid graph. Write YAML with stable key order (LinkedHashMap) matching the existing layout closely enough to diff cleanly (block style for tasks is fine; flow style for phases/gates optional).

## Design constraints
- Inject `java.time.Clock` and a small `Git` interface (one method: commitExists) so tests need no real git/time; production impl uses `ProcessBuilder`.
- Keep it small: plain classes/records, no framework, no reflection tricks.
- Tests: JUnit, use `@TempDir` for files. Mutation gate must pass with zero exclusions except none — if an equivalent mutant appears, simplify the code instead.

## Done when
- `mvn -q -B verify` from repo root exits 0 (JaCoCo 100%/100%, PIT 100%).
- `scripts/taskctl validate`, `next`, `critical-path`, `report` run against the real `docs/execution/task-graph.yaml`; after `next`, T02a/T02b must NOT be READY (T01 not DONE), only T01 is RUNNING. Do NOT commit; the lead commits.
- Write `docs/execution/reports/T01-taskctl.md` (≤250 words): status, tests, coverage/mutation result, anything unmet, NEW_TASK_REQUEST if any.

## Token discipline
Read only this brief, `pom.xml`, `docs/execution/task-graph.yaml`, `.claude/skills/ponytail/SKILL.md`. Pipe Maven output through `grep -v Picked | tail -40`. Reply to the lead in ≤150 words.
