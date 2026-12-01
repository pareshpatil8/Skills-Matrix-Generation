# Brief R2-fix: Fix R2 findings (owner: agent-b)
Work ONLY in worktree `.worktrees/R2-fix`. Ponytail `full`; never cut security, provenance or tests. Gate 100%/100%: focused tests and package-scoped PIT. Do NOT run the full `mvn verify`; the lead gates. Run `mvn -q -B test -pl backend/smg-app -am` once at the end, in the foreground, and check JaCoCo for touched classes. Migration: **V25** (V23 is T24's, V24 is R5's, V26 is reserved for T25). Read `docs/execution/reports/R2.md` (findings with file:line) and only the code it cites. Test hygiene: clean up shared-H2 rows, pass in both test orders, no timing-dependent assertions, every assertion can fail.

Fix, each with a test that fails before the fix:
1. **Sev1, discovery in production:**
   - Run `GitLabDiscovery.discover` for the endpoint(s) on run open (before the scope freeze) and on refresh. A `GITLAB_DISCOVER` task or a direct call, whichever fits RunService's transaction rules.
   - Also run it on a schedule (a daily `DeltaScheduler` tick is fine).
   - Projects no longer visible become MISSING (DRD 274), so `sourceAvailable` works.
   - T38 scope settings filter what discovery activates.
   - Change `EvidenceSliceTest` so it no longer hand-inserts `gitlab_project`: the stubbed GitLab serves the projects list and discovery creates the row.
2. **Sev2 #2, merged commits:** store MR commits from non-squash merges as COMMIT objects (dedupe by SHA through the existing fingerprint), so no commit dated before the watermark is lost. Attribution credits them. Test: a non-squash MR whose commits predate the watermark is fully stored and attributed.
3. **Sev2 #3, Sonar cursor:** subtract a configurable overlap (default 1 h) from the issue mark; re-reads stay idempotent.
4. **Sev2 #4, webhook amplification:**
   - Apply a per-IP `ClientThrottle` (or equivalent) before the secret lookup.
   - Audit only the first rejection per (IP, endpoint) per window, counting the suppressed ones in the next audit row.
5. **Sev2 #5, evidence query:**
   - No unbounded `IN`: chunk to ≤500, or join the persisted contribution rows.
   - LEFT JOIN `gitlab_project` so Sonar references appear.
   - Test with more than 1000 contributions (H2 is fine; assert chunking via the result count).
6. **Sev3 #6:** remove the 190-character scope cap. Audit a count plus a SHA-256 of the scope list instead. Keep the DB column bound (validate against the column size).
7. **Sev3 #7:**
   - `SonarClient` handles 429/Retry-After like the GitLab client (capped).
   - A 401/403 on a previously working project or token, or a 404 on a linked project, is recorded as source unavailable or revoked (not as a capability gap) and surfaces `sourceAvailable=false` in the evidence API.
8. **Sev3 #8:** Sonar links resolve by GitLab project id, not by path, with the uniqueness scoped per endpoint (V25).
9. **Sev3 #9, webhook part only:** stop storing raw webhook bodies; keep only the routing fields the drain needs (event type, project id, object refs). The MR-revision payload size question is out of scope here: add a NEW_TASK_REQUEST note in your report.
10. **Sev3 #10:** `UNIQUE(endpoint_id, idempotency_key)` in V25, replacing the global key.
11. **Sev4 #11:** delete the reflection test; inject `Clock` in place of the bare `now()` calls.
12. **Sev4 #12:** an approver who is also the MR author gets no APPROVER credit.
13. **Sev4 #13:** add a sentence to `docs/runbooks/webhooks.md`: forwarded headers are trusted only when the app is reachable through the router or reverse proxy alone.

Done when package tests and PIT are 100%, smg-app tests pass, and the work is committed on `task/R2-fix`. Write `docs/execution/reports/R2-fix.md` (≤250 words: per finding, fixed or not with the reason; the real sha). Reply ≤150 words.
