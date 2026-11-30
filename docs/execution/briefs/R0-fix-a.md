# Brief R0-fix-a — data/security fixes from review R0 (owner: agent-a)

Read `docs/execution/reports/R0.md` items 4, 5, 6, 8, 10 and fix them. Gate unchanged (100%/100%). Apply Ponytail `full`.

1. Item 4: in `docs/design/data-model.md`, time columns that take part in UNIQUE or PK keys use `TIMESTAMP` holding UTC (not TSTZ). State the convention explicitly. Check `V1__foundation.sql` for any such key and fix it.
2. Item 6: `backend/smg-db` Oracle IT reads the password from the env var inside the test, never via `systemPropertyVariables` (so it never reaches surefire XML).
3. Item 8: V1 is not deployed anywhere yet, so edit `V1__foundation.sql` in place (record this in the report).
   - `audit_event` gets the DRD §13.2 fields (grep DRD lines 262–269): reason, and prior/new value or version references, as the DRD requires.
   - `username` is case-insensitively unique: store it normalised to lower case, enforced with `CHECK (username = LOWER(username))` (portable to H2 and Oracle), plus tests.
4. Item 5: add the four missing threats, with mitigations and owning tasks, to `docs/design/threat-model.md`:
   - Endpoint/Qwen URL re-pointing (credential exfiltration/SSRF). Mitigation: re-confirm the secret and audit on URL change, plus an egress allowlist.
   - D-06 plaintext bearer key and response spoofing (integrity). Mitigation: HTTP mode warns, findings must pass claim validators, and a recommended reverse-proxy TLS.
   - HTTPS→HTTP redirect downgrade. Mitigation: never follow scheme-changing redirects.
   - CSV/Excel formula injection in exports. Mitigation: escape leading `= + - @`, tab and CR (T28).
5. Item 10: cite the PR-F IDs listed in the review in both design docs where each applies.

Done when: `mvn -q -B verify` exits 0 from the repo root. Report ≤200 words to `docs/execution/reports/R0-fix-a.md`. Do not commit. Write only in `docs/design/`, `backend/smg-db/` and your report. Another agent is editing `tools/taskctl` concurrently; do not touch it. Reply ≤120 words.
