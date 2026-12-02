# Brief R7-fix: Fix R7 findings (owner: agent-c)
Work ONLY in worktree `.worktrees/R7-fix`. Ponytail `full`; never cut RBAC, audit, masking, accessibility, error handling or tests.
- **Gates:** backend focused tests + package-scoped PIT per touched package (one at a time) at 100%, JaCoCo 0 missed for touched classes; frontend `cd frontend && npm run -s gate` (Vitest 100%, Stryker 100%). No full `mvn verify`; run `mvn -q -B test -pl backend/smg-app -am` once at the end. Regenerate `api/openapi.json` (AppTest) if contracts change.
- **Migration:** only if needed, **V34** (V33 = T46).
- **Concurrency:** T46 (publication/scoring) and T48 (`report/ReportFiles.java`) run in parallel; do not edit `ReportFiles.java`, `Publication.java`, `ScoringTask.java`.
- Every fix has a test that fails before it.

Read `docs/execution/reports/R7.md`. Confirm each finding first; skip and explain any that are wrong.

Fix: #1 meanGap null when mixed; #2 export metadata: scope label, period/source cutoff, methodology and model version per PRD §9.3 (grep PRD for the exact list); #3 SSE resume from the client cursor (`after`/`Last-Event-ID`) with no gap between poll and subscribe; #4 staffing shows an "unknown evidence" count; #7 pilot cohort NULL-ECI bucket; #8 export job failures caught, job marked FAILED and audited, queue not blocked; #9 role-gap cells show methodology, scope and as-of; #10 launch idempotency key (DRD §11.1; grep it); #11 single-use download via conditional UPDATE; #12 download and generation re-check VIEW_ASSESSMENTS and scope; #13 a back-dated developer role never rewrites a closed period (reject overlap with 409 or insert a new period, your choice; justify).
Out of scope: #5 and #6 (go to T47).

## Done when
Committed on `task/R7-fix` (do not push). Report `docs/execution/reports/R7-fix.md` (≤250 words, standard format, real sha, tests, PIT, Stryker).
