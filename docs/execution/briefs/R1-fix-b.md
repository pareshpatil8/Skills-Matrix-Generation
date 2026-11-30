# Brief R1-fix-b — frontend fixes from review R1 (owner: agent-b)
Read `docs/execution/reports/R1.md`. Fix Sev3 #5, Sev4 #1 and #3. Work ONLY in worktree `.worktrees/R1-fix-b`. Ponytail `full`. Gate: `npm run gate` (typecheck + Vitest 100% + Stryker 100%). Run `npm ci` in the worktree's `frontend/` first.
1. Sev3 #5: the login page primes the XSRF cookie (call `GET /api/v1/auth/me`, tolerating 401) before submit, so the first sign-in works. If the login POST gets a CSRF 403, re-prime and retry once. Add a test for the first-visit flow.
2. Sev4 #1: when server logout fails, show an error and keep the user informed. Do not silently pretend the session ended. (Local state may still clear, but the user must see that server logout failed.)
3. Sev4 #3: include `main.ts` in coverage. Make it testable (for example export the bootstrap function) instead of excluding it.
Done when `npm run gate` and `npm run build` pass in the worktree's `frontend/`. Report ≤150 words in `docs/execution/reports/R1-fix-b.md` (in the worktree). Commit locally on task/R1-fix-b; never push. No background processes left. Reply ≤100 words.
