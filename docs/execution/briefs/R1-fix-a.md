# Brief R1-fix-a — security fixes from review R1, backend (owner: agent-a3)
Read `docs/execution/reports/R1.md`. Fix Sev2 #1, Sev3 #1–#4 and Sev4 #2 and #4. Work ONLY in worktree `.worktrees/R1-fix-a`. Ponytail `full`; never cut security. Gate 100%/100%. Migrations are immutable (next free number V10; V8/V9 are reserved for T07/T08).
1. Sev2 #1: a `base_url` change requires the plaintext secret in the same request (re-encrypted into the alias, or into a new alias). Re-sending the existing alias id is refused (400). Prod startup fails if `smg.sources.allowed-hosts` is empty. Replace the test at `SourceApiTest:203-205` with a refusal test.
2. Sev3 #1 (lockout race): on password success, a conditional `UPDATE … WHERE status='ACTIVE'` (or equivalent) gates session creation. If no row changed, return the generic 401. Add a concurrency test.
3. Sev3 #2: refuse changes to your own roles or status (403, audited).
4. Sev3 #3: source and credential audit records old→new for every changed field (never secrets).
5. Sev3 #4: per-client-IP rate limit on login and on anonymous audit-writing paths. In-memory token bucket (Caffeine allowed; add it now as the stack's local cache) with configurable rate. Excess → 429, with at most one audit row per throttle window.
6. Sev4 #2: AES-GCM AAD bound to the alias id. Existing ciphertexts: none in prod, so no migration of data is needed. Document it.
7. Sev4 #4: lockout counter UPDATE and the decision made atomic (single conditional UPDATE … RETURNING-equivalent, or SELECT FOR UPDATE). `ACCOUNT_LOCKED` is audited exactly once.
Done when `mvn -q -B verify` exits 0 in the worktree. Report ≤200 words in `docs/execution/reports/R1-fix-a.md` (in the worktree). Commit locally on task/R1-fix-a; never push. No background processes left running. Reply ≤120 words.
