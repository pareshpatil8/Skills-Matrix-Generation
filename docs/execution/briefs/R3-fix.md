# Brief R3-fix: Fix R3 findings (owner: agent-b)
Work ONLY in worktree `.worktrees/R3-fix`. Ponytail `full`. Gate 100%/100%: package-scoped PIT (`com.smg.orchestration.*`, `com.smg.events.*`) while iterating. Do NOT run the full `mvn verify` (the lead gates). Read `docs/execution/reports/R3.md` and only the code it cites. No migrations (#6 is a code change only).

Fix, each with a test that fails before the fix:
- **Sev2 #1:** SSE dispatch must never block the scheduler. Give the SSE pump its own bounded executor with a per-send timeout, so a slow client is dropped, and set `spring.task.scheduling.pool.size` ≥ 4. Test: a stalled emitter does not delay `recoverExpiredLeases`.
- **#2:** when a parent ends FAILED_TERMINAL with its retries used up, fail its dependents with `DEPENDENCY_FAILED` and publish an event. A manual retry of the parent revives them.
- **#3:** on `LeaseLostException` from the heartbeat, interrupt the handler thread and do not settle.
- **#4:** cancel publishes TASK_STATUS events for every task it changes, including tasks of other runs that fail as orphans.
- **#6:** add FALLBACK_RUNNING to `RECOVER_SQL`.
- **#7:** cap `defer`'s `max_attempts` growth with a configured ceiling, then wait without growing.
- **#8:** document in `docs/design/data-model.md` that gap-free replay assumes a single-instance Oracle (RAC needs identity `ORDER`; add it to the backlog note). No migration edit.
- **#9:** lock rows in a deterministic order (one row at a time in id order) in `cancel` and `attachOrCreate`.

Out of scope: #5 (needs T23's run table; note it there).

Done when the package tests and package PIT are 100%, the smg-app tests pass, and the work is committed on `task/R3-fix`. Report: `docs/execution/reports/R3-fix.md` (≤250 words, with the real sha). Reply ≤150 words.
