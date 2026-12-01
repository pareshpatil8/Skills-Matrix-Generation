# R3-fix: fixes for R3 findings

Task R3-fix / Status: DONE (pending lead gate) / Commit: see `git log task/R3-fix` (last code commit before this report).

| # | Result |
|---|---|
| 1 | Fixed. `EventStream.dispatch` hands each idle subscriber to its own `smg-sse` pool (`send-threads`, default 4) and returns; a send stuck longer than `send-timeout` (default PT10S) drops the subscriber. `spring.task.scheduling.pool.size: 4`. Tests: stalled emitter, dispatch plus `recoverExpiredLeases` under preemptive timeout, drop at the timeout, wiring pool size. |
| 2 | Fixed. `TaskEngine.failOrphans`: dependents of a FAILED_TERMINAL parent get `DEPENDENCY_FAILED` (cascading) on fail and on lease recovery, with events. `retry` revives them when the parent is requeued and never requeues them alone. |
| 3 | Fixed. `Attempt` interrupts the handler thread on `LeaseLostException`, skips `settle`, clears a late interrupt. |
| 4 | Fixed. `cancel` publishes TASK_STATUS (own and other runs' orphans) before the subscriptions are marked CANCELLED. |
| 5 | Out of scope (needs T23's run table); note it there. |
| 6 | Fixed. FALLBACK_RUNNING added to `RECOVER_SQL`. |
| 7 | Fixed. `smg.orchestration.max-attempts-ceiling` (default 20). At the ceiling `defer` gives the attempt back (ck_task_attempts forbids attempt_count above max_attempts), so max_attempts never grows. |
| 8 | Fixed (docs only), `docs/design/data-model.md`. |
| 9 | Code changed (rows locked one at a time in id order in `cancel` and `attachOrCreate`). NO fails-before test: H2 locks in order, so the difference shows only on Oracle. |

Tests: `mvn -q -B test -pl backend/smg-app -am` passed. Package PIT run in three scoped runs: 100% line coverage, 0 survivors in the final runs (TaskWorkers and TaskEngine 108/108; other orchestration classes and EventStream had no survivors); JaCoCo has no missed line or branch in either package.
