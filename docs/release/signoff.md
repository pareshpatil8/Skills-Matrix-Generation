# Release sign-off (T30)

Binding criteria: `docs/execution/AGENT_LEAD_EXECUTION_PLAN.md` §9, PRD §13. Status: **Met** (cited evidence) · **Open-user** (owned by the user after install) · **Open** (work outstanding).

## Release criteria

| # | Criterion | Status | Evidence / what remains |
|---|---|---|---|
| 1 | Every PR-F and AT-01–22 maps to an automated test | Met | `traceability.md`: 101 rows, 0 gaps, 320 test refs re-checked 2026-12-05; gaps NTR-1…6 closed by T54–T62 |
| 2 | Functional acceptance of core capabilities (automated) | Met (automated scope) | 93/101 rows full, all green in gate d3dc56b. 8 partial (PR-F040, PR-F044, PR-F045, PR-F051, PR-F057, PR-F058, AT-19, AT-20): the remaining part needs the pilot, the real environment or production load (rows 6–8, 10) |
| 3 | Quality gate 100% (JaCoCo, PIT, Vitest, Stryker) | Met | `evidence.md` §2, `reports/T60-gate.txt` GATE PASS d3dc56b |
| 4 | No open Sev-1/2 defect | Met | `evidence.md` §6: every Sev-1/2 from R0–R7 and the R2 re-review closed by a gated fix |
| 5 | No unresolved critical/high security finding | Met (limited scope) | `security.md` (T57): gitleaks full history 0 real, Maven 0 CVE, npm 0 High/Critical (5 Moderate dev-only, justified), ZAP baseline 0 High; Medium CSP gap fixed in T63 (header + browser check, ZAP not re-run). Authenticated/active ZAP and a 19c/TLS-terminator run remain post-install. Limits: CVE data from the Trivy DB only (NVD/OSV/OSS Index blocked here); ZAP passive, unauthenticated, dev profile; TLS/HSTS not reviewed. Re-run `scripts/security/*.sh` on the target host to widen |
| 6 | Representative pilot on 2–3 technologies (D-03: Java/Spring Boot, Angular, Oracle SQL) | Open-user | Pilot workspace UI-17 tested (`scoring/PilotControllerTest`, `pilot-page.spec.ts`); pilot not run |
| 7 | Sampled review of scores, explanations, attribution (AT-20, PR-F040, PR-F058) | Open-user | Tooling as row 6 plus the calibration report (T60, `scoring/PilotControllerTest`, CSV export); needs adjudicated pilot reviews |
| 8 | Deployment smoke on each target (PR-F045) | Open-user | `scripts/smoke/smoke.sh`, `smoke.ps1`; runbooks `docs/runbooks/windows.md`, `openshift.md` |
| 9 | Oracle compatibility | Met (23ai, predates V36, V38, V39: re-run `scripts/oracle-it-local.sh` post-install) / Open-user (19c) | `reports/oracle-it-evidence.txt`; 19c run is optional T02b |
| 10 | Accuracy/performance numbers reported against targets (binding only per D-04) | Open | Not measured: the benchmark and calibration tools exist (T58, T60) but need a real Qwen, GitLab data and the pilot |

## Post-install items the user owns

1. Pilot on D-03 technologies with sampled SME review (AT-20, PR-F040, PR-F058); log issues and actions before production.
2. Optional real-environment checks: T02b (Oracle 19c, Qwen, GitLab, Sonar reachability via `scripts/env-check/`) and T09-ENV.
3. GitLab tokens: Reporter role, scopes `read_api` and `read_repository`, with an expiry (`docs/runbooks/gitlab.md`).
4. Run `scripts/smoke/` on each deployed target and keep the output as PR-F045 evidence.
5. Delete `SMG_BOOTSTRAP_ADMIN_*` after first login (`docs/runbooks/windows.md`).

## Approvals

| Role | Name | Decision (approve / reject) | Date | Signature |
|---|---|---|---|---|
| Product Owner | | | | |
| Technical Lead | | | | |
| QA | | | | |
| Security | | | | |
| DBA/Platform | | | | |
| Assessment SME | | | | |
