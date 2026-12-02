# Brief R6-fix: Fix R6 findings (owner: agent-c)
Work ONLY in worktree `.worktrees/R6-fix`. Ponytail `full`; never cut DB integrity, audit, RBAC, evidence lineage or tests.
- **Gates:** focused tests and package-scoped PIT for each touched package, at 100%; JaCoCo 0 missed lines and branches for touched classes. Do NOT run the full `mvn verify`; the lead gates. Run `mvn -q -B test -pl backend/smg-app -am` once at the end, in the foreground.
- **Migration:** **V32** if needed (V29 = T28, V30 = T45).
- **Concurrency:** two other agents build on this 4-core host; scope PIT to one package at a time; no background builds.
- **Test hygiene:** every fix gets a test that fails before it; clean shared-H2 rows; pass in both test orders; no timing assertions.

Read `docs/execution/reports/R6.md` (findings with file:line). Confirm each finding against the code first; if one is wrong, say why in your report and skip it.

Fix:
1. **#1 canonical rows never retire:** in an org-wide run, canonical pairs in scope with no contributions get an INSUFFICIENT result, so the projection moves with a reason (never 0).
2. **#2 squash credit:** AUTHOR links resolving to more than one distinct developer → `AMBIGUOUS_AUTHOR` FIX_ATTRIBUTION gap, no credit.
3. **#3 Sonar limitations:** in-scope `sonar_coverage` rows not AVAILABLE appear in the run's limited sources / `coverageJson`, so the run is not shown as complete.
4. **#4 progression:** filter by scope (canonical by default, optional `scopeKey`), and mark a break whenever consecutive points differ in methodology. Update `api/openapi.json` (AppTest) if the contract changes; keep the T26 UI-06 page working (adjust its spec only if needed).
5. **#5** zero-row canonical insert retries via the locked update path.
6. **#6** `observe()` duplicate key: catch per candidate, skip.
7. **#7** RESCORE source: latest published run with `members_frozen_at` set.
8. **#8** ratings need a dedicated permission (V32, granted to the roles that should rate; check the seed roles), audited.
9. **#10** rating audits use the right category.

Out of scope: #9 write-path cost (tracked as a separate task). Anything else goes in a NEW_TASK_REQUEST.

## Done when
Committed on `task/R6-fix` (do not push). Report `docs/execution/reports/R6-fix.md` (≤250 words, standard format, real sha, tests, PIT).
