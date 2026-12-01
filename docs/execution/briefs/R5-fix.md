# Brief R5-fix: Fix R5 findings (owner: agent-b)
Work ONLY in worktree `.worktrees/R5-fix`. Ponytail `full`. Gate 100%/100%: focused tests and package-scoped PIT (`com.smg.scoring.*`, `com.smg.taxonomy.*`). Do NOT run the full `mvn verify`; the lead gates. Run `mvn -q -B test -pl backend/smg-app -am` once at the end, in the foreground, and confirm JaCoCo shows 0 missed lines and branches for touched classes. Read `docs/execution/reports/R5.md` (findings with file:line) and `docs/execution/decisions.md` DEC-013. No timing-dependent tests.

Fix, each with a test that fails before the fix:
1. **Sev1 (DEC-013):**
   - Amend `V18__scoring.sql` in place: both `as_of` columns become `TIMESTAMP` (no zone) holding UTC.
   - Adapt the Java code that writes and reads `as_of` to UTC `LocalDateTime`/`Timestamp` (see data-model.md:175).
   - Add a test in `backend/smg-db` (MigrationTest or a new class) that parses every `db/migration/*.sql` and fails if a `TIMESTAMP WITH TIME ZONE` column appears in any UNIQUE or PRIMARY KEY constraint or unique index. It must fail on the old V18.
2. **Sev2 #2:**
   - `submit` requires the methodology's taxonomy to be ACTIVE or RETIRED (an ACTIVE or RETIRED taxonomy is immutable; confirm or enforce that).
   - Taxonomy activation and candidate approval refuse the same user who imported or proposed (403 + DENIED audit), as with methodologies.
   - The seed methodology stays DRAFT (no change needed beyond the check).
3. **Sev2 #3 (PR-F041):** `approve` requires a non-blank `sampleReviewRef` (reference to the sampled-validation evidence, max 500 chars), stored on `method_approval`. Add the column in a new migration **V24** (V23 is T24's). Regenerate and commit `api/openapi.json`.
4. **Sev2 #4:**
   - Set explicit `spring.servlet.multipart.max-file-size` and `max-request-size` (5 MB) in `application.yml`.
   - Set POI `ZipSecureFile` limits (min inflate ratio, max entry size) before parsing.
   - Reject over-limit files with 413/400 and leave approved data unchanged.
   - Test: a high-ratio crafted xlsx is refused.
5. **Sev3 #5:** corroboration counts distinct source objects (`so.id`), not versions.
6. **Sev3 #6:** remove the vacuous Qwen mocks. Add a test asserting that no class in `com.smg.scoring` depends on `com.smg.ai` (a simple classpath/bytecode scan or reflection over imports; no new dependency unless trivial).
7. **Sev3 #7:** validate at submit that rule indicators exist in the bound taxonomy and that gate values are within bounds; 400 with reasons.
8. **Sev4 #8:** convert `TaxonomyExcel` to an interface and delete the reflection test.
9. **Sev4 #9:** audit `METHODOLOGY_APPROVED` (with sampleReviewRef) in addition to `METHODOLOGY_ACTIVATED`.

Done when package tests and PIT are 100%, smg-db tests pass (including the new scanner), smg-app tests pass, and the work is committed on `task/R5-fix`. Write `docs/execution/reports/R5-fix.md` yourself (≤250 words: per finding, fixed or not with the reason; the real sha; results). Reply ≤150 words.
