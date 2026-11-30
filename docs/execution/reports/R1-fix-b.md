# R1-fix-b report (agent-b, frontend)
- Sev3 #5: login page calls GET /auth/me on open (401 tolerated). `SessionService.login` retries once after a 403, re-priming via /me first. Tests: open-time prime, first-visit 403 flow, double 403 gives up.
- Sev4 #1: `logout()` returns boolean. On server failure the session is kept (user is still signed in on the server) and the header shows a `role=alert` message; retry clears it. Tests in session and app specs.
- Sev4 #3: `main.ts` removed from the Vitest exclude list; new `main.spec.ts` mocks `bootstrapApplication` and covers success and failure paths.
- Gate: typecheck, Vitest 100%, Stryker 100% (146 mutants killed); `npm run build` passes.
- Skipped: no a11y focus move to the logout alert (role=alert is announced).
