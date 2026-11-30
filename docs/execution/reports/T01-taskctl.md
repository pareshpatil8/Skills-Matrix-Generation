# T01-taskctl report (agent-c)

Status: COMPLETE, not committed.

Delivered
- Module `tools/taskctl` (snakeyaml from BOM, JUnit only), shaded runnable jar `target/taskctl.jar` (Main-Class `com.smg.taskctl.Cli`; `main` lives in Cli to avoid an uncoverable private constructor).
- `scripts/taskctl` wrapper (builds the jar if missing).
- All ten commands: validate, critical-path, next, claim, heartbeat, status, complete, add-child, recover, report.
- Clock and Git are injected; `ProcGit` uses ProcessBuilder. The sha must be 7-40 hex characters before reaching git.

Verification
- `mvn -q -B verify` from root: exit 0. JaCoCo line and branch 100%. PIT mutation 100%, test strength 100%, line coverage 100%, no exclusions.
- Tests: CliTest, ProcGitTest, MainTest (real git in a temp repo).
- Real `docs/execution/task-graph.yaml`: validate prints OK. critical-path totals 88 points through T01, T02a, T03 and onward to R8. report shows BLOCKED=40 and RUNNING=1.
- `next` was run on a scratch copy, not the real file. The real file is outside my write scope, and a save re-emits YAML (quoting differs; keys and order are preserved). On the copy, nothing was promoted: only T01 RUNNING, and T02a and T02b stay BLOCKED.

Notes
- `add-child` takes a phase id as `<parent>`.
- Saved YAML drops redundant quotes on titles, so the first save of the real graph produces a cosmetic diff of about 59 lines.
- Unmet: none.
- NEW_TASK_REQUEST: none.
