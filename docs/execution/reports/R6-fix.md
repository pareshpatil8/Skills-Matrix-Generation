# R6-fix report (agent-c)
- **Task:** R6-fix / **Parent:** R6 / **Status:** READY_FOR_GATE / **Progress:** 100%
- **Commit:** 917140f on `task/R6-fix` (base 86b205a). Not pushed.
- **Tests:** `mvn -q -B test -pl backend/smg-app -am`: 1090 run, 0 failures.
- **PIT (package-scoped):** publication 126/126, scoring 248/248, evidence 207/207, assessment 131/131, audit 13/13 (with security tests). 100% line coverage, 100% strength.
- **Acceptance 9/9:**
  1. An org-wide run writes an INSUFFICIENT `NO_EVIDENCE` score (no proficiency, ECI null) for each canonical pair of a frozen member left without evidence (`Publication.orgWide`).
  2. AUTHOR links that resolve to more than one developer give `AMBIGUOUS_AUTHOR`.
  3. In-scope `sonar_coverage` rows that are not AVAILABLE are added to `limitedSources`. Because DEVELOPER_COVERAGE is always UNAVAILABLE, every Sonar-linked run is now SUCCEEDED_WITH_LIMITATIONS. This follows the brief literally; the lead should confirm it is intended.
  4. Progression shows canonical snapshots by default (new column `assessment_snapshot.canonical`, V32, no backfill: older snapshots show only by `scopeKey`), or `?scopeKey=`. Breaks are computed between consecutive points, across page edges too. openapi.json regenerated; UI-06 unchanged.
  5. When the canonical insert writes 0 rows, it goes through the locked update path again.
  6. `observe()` skips a candidate that hits DuplicateKeyException.
  7. RESCORE uses the latest published run that has frozen members.
  8. New `RATE_RESULTS` permission (V32), granted to SME_REVIEWER and OFFICIAL_RATING_APPROVER. The lead should confirm these are the right roles.
  10. New audit category `RATING` (enum and V32 check).
- **Blockers:** none. **New task requests:** none.
- **Next action:** lead runs the gate. **Last update:** 2026-12-02
