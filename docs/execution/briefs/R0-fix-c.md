# Brief R0-fix-c — taskctl hardening from review R0 (owner: agent-c)

Read `docs/execution/reports/R0.md` items 3, 7, 9 and fix them in `tools/taskctl`. Gate: 100% line/branch + 100% PIT (unchanged). Apply Ponytail `full`.

1. `complete <task> <sha>` must refuse unless ALL hold:
   - status ∈ {RUNNING, TESTING, REVIEW, FIXING}
   - every dependency satisfied (task DONE or gate RESOLVED)
   - `reports/<task>-gate.txt` first line is exactly `GATE PASS <sha>`
   - `reports/<task>-gate.log` exists and contains `BUILD SUCCESS`
   - git confirms the commit exists AND is an ancestor of (or equal to) `HEAD`, AND, when `base_commit` is set, `base_commit` is an ancestor of `sha`

   Extend the `Git` interface (`isAncestor(a, b)` via `git merge-base --is-ancestor`).
2. `status <task> <STATUS>` must refuse READY when dependencies are unmet, and refuse RUNNING/TESTING/FIXING when the task has no owner. Setting one of those statuses refreshes the lease. DONE is still refused, as today.
3. `Graph.save` must be atomic: write a temp file in the same directory, then `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`.
4. New command `link <task> <dependency>`: add a dependency, refusing an unknown id, a duplicate, or a cycle; save only if valid.
5. Update the command list in `CLAUDE.md` "Task protocol" (add `link`). Note in `docs/execution/reports/R0-fix-c.md` that CI on the pushed sha is the independent check of gate results.

Done when: `mvn -q -B verify` exits 0 from the repo root; `scripts/taskctl validate` prints OK on the real graph. Report ≤200 words to `docs/execution/reports/R0-fix-c.md`. Do not commit. Write only in `tools/taskctl`, `CLAUDE.md` (that one line) and your report. Reply ≤120 words.
