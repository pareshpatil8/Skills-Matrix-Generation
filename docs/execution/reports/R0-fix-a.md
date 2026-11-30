# R0-fix-a report (agent-a)
Status: DONE for items 4, 5, 6, 8, 10. Not committed.
- Item 4: data-model.md states the convention (key time columns `effective_from`/`valid_from`/`as_of` are TIMESTAMP holding UTC; TSTZ elsewhere). V1 has no time column in a key, so no SQL change needed.
- Item 6: smg-db pom no longer defines or passes `smg.db.password`; MigrationTest reads `SMG_ORACLE_PASSWORD` from the env (Oracle only). Surefire XML cannot contain it.
- Item 8: V1 edited in place (not deployed anywhere yet). audit_event gained reason, prior_version_id, new_version_id. app_user has `CHECK (username = LOWER(username))`. Tests: valid audit row with new columns; mixed-case and case-variant duplicate rejected.
- Item 5: threat-model rows 22-25 (URL re-pointing, D-06 key/spoofing, redirect downgrade, formula injection) with mitigations and owners.
- Item 10: PR-F ids cited in both docs (header plus per-row).
Verify: `mvn -q -B verify -pl backend/smg-db -am` exits 0 (100% JaCoCo/PIT gate). Full-root verify currently fails in tools/taskctl (CliTest compile: Git no longer functional interface), which is the other agent's in-progress work.
