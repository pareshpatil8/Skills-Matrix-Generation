# R7-fix report (agent-c)

- **Task:** R7-fix / **Parent:** R7 / **Status:** DONE, awaiting the lead's gate / **Progress:** 100%
- **Commit:** code in 92ebc6c, on `task/R7-fix`, not pushed
- **Fixes (each with a test that fails before it):**
  - #1: when results are mixed, meanGap is null.
  - #2: the export carries scope, period and cutoff, methodology, and model/prompt versions, plus a SCOPE field. Shortcut: model versions are not filtered by as-of.
  - #3: SSE resumes from `after`.
  - #4: staffing shows a count of developers with unknown evidence.
  - #7: results without an ECI go in a noEci bucket.
  - #8: a failed export job is marked FAILED and audited, so the queue moves on.
  - #9: role-gap rows show their basis (methodology, scope, as-of).
  - #10: launch needs an Idempotency-Key (V34). A retry with the same key returns the same run.
  - #11: a download is single-use, enforced by a compare-and-set.
  - #12: download and generation re-check the requester's rights. There is no per-user data scope to check.
  - #13 was only partly valid: overlapping a closed period now gets 409.
- **Tests:** 1133 passed. JaCoCo shows 0 missed in touched classes. Package PIT 100%, Vitest 100%, Stryker 100%.
- **Acceptance:** 11/11 / **Blockers:** none
- **Note:** package-scoped PIT on events leaves one survivor in Outbox, which I did not touch. Only tests outside the package kill it.
- **New task requests:** none / **Next:** lead gate / **Updated:** 2026-12-02
