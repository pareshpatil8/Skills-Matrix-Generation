Task: R2-fix · Parent: R2 · Status: DONE, awaiting gate · Code head: 65304c8
Tests: scoped PIT 100% and JaCoCo 0 missed on touched classes; smg-app suite green (998, before the final SonarClient refactor, re-tested alone); shared-DB classes pass in both orders. Acceptance 13/13.

1. Fixed. `GitLabDiscovery.refresh` runs on run open (not TARGETED_DELTA), on refresh, on `startScheduled`, on a daily `DeltaScheduler.discover` tick (`smg.gitlab.discovery-cron`, default 03:17), and in the drain for unknown webhook projects. Best effort: an unreadable endpoint keeps its rows. EvidenceSliceTest discovers from the stub.
2. Fixed. A merged non-squash MR stores its commits as COMMIT objects. A COMMIT is stored once per SHA.
3. Fixed. `smg.sonar.issue-overlap` (PT1H); the cursor never moves back.
4. Fixed. Per-IP window (`smg.webhook.client-rate-limit-per-minute`, 3000) runs before the secret lookup. One bad-token audit per (IP, endpoint, minute), counting suppressed ones.
5. Fixed. OR-ed IN lists of 500 or fewer; LEFT JOIN of the GitLab project and the Sonar link.
6. Fixed. 4000-character column bound; audit logs the count and SHA-256.
7. Fixed. Sonar 429 is retried (capped). 404, or 401/403 on a project that worked before, gives FAILED coverage, a MISSING link (V25) and `sourceAvailable=false`.
8. Fixed. Links resolve to `gitlab_project.id`, UNIQUE(endpoint_id, project_id) (V25).
9. Fixed. The body is dropped; `object_ref` is kept.
10. Fixed. UNIQUE(endpoint_id, idempotency_key) (V25).
11. Fixed. 12. Fixed. 13. Fixed (runbook).

NEW_TASK_REQUEST: Bound MR-revision payload size (R2 #9, part 1). Parent R2; deps T07; impact DRD §5.3 growth; evidence: size test; effort M.
Risk: V25 fails on a link matching no single discovered project path (pre-release, intended).
