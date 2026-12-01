# R5-fix report (agent-b)
Task R5-fix / Parent R5 / Status: ready for gate / Branch `task/R5-fix` on 9fec598, commits 10fbe05..HEAD.

1. Sev1 fixed: V18 `as_of` is now `TIMESTAMP` (UTC). Scoring writes UTC `LocalDateTime` and the API returns it at UTC. New smg-db `KeyTimeZoneTest` scans every migration for TSTZ in keys; it failed on the old V18.
2. Fixed: submit returns 409 unless the taxonomy is ACTIVE or RETIRED (both already immutable through `draft()`). Self-activation of a taxonomy (by `created_by`) and self-approval of a candidate return 403 and leave a committed DENIED audit row.
3. Fixed: approve requires `sampleReviewRef` (non-blank, max 500 chars). It is stored by V24, which has a CHECK and also adds `taxonomy_version.created_by`. openapi regenerated.
4. Fixed: multipart limit is 5MB (413 from Spring; asserted through config, since MockMvc bypasses the limit). POI limits are 50x inflate ratio and 20MB per entry. Crafted ratio and size bombs are refused with the existing 422 UNREADABLE_FILE, not 400.
5. Fixed: source = `so.id`.
6. Fixed: mocks removed. `ScoringIsolationTest` scans the bytecode for `com/smg/ai/`.
7. Fixed: unknown indicators and gate bounds return 400 with reasons. Invalid params changed from 409 to 400.
8. Fixed: `TaxonomyExcel` is an interface; the reflection test is gone.
9. Fixed: `METHODOLOGY_APPROVED` is audited with the ref.

Results: smg-app with `-am`: 1022 tests, 0 failures. JaCoCo: 0 missed lines or branches. PIT: scoring 190/190, taxonomy 100%.
Notes: data-model.md is not updated for V24. I installed smg-db to ~/.m2 once, with the amended V18 but without V24.
