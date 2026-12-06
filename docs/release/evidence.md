# Release evidence (T30)

All paths are under `docs/execution/reports/` unless stated. Collected 2026-12-04, refreshed 2026-12-05 after GATE PASS d3dc56b.

## 1. Last GATE PASS per task (`<task>-gate.txt`)

| Task(s) | GATE PASS sha |
|---|---|
| T01 | f6adf0d |
| T02a | da1cf4e |
| T03 | 874bfb5 |
| T04, T31, R0 | 2d5f6b8 |
| T05, T12, T32 | 3e810be |
| T06, T13, T17, T35 | 6e6730d |
| T07, T36, R1 | e3d2560 |
| T08 | b739057 |
| T09 | 7fedd4d |
| T10 | 860bb54 |
| T11 | 6683cbf |
| T14, T20 | 2e4c5cc |
| T15 | f694a80 |
| T16 | 9ac7f8b |
| T18 | c240139 |
| T19 | fb5f444 |
| T21 | 0cbff78 |
| T22, R3, R4 | 8027928 |
| T23, T39, R5 | 49e3305 |
| T24 | f4bb491 |
| T25, T42 | b7e81ee |
| T26 | 90a583a |
| T27, T41, T43, T44 | d681e5b |
| T28, T45, R6 | f085592 |
| T29 | f7ca143 |
| T33 | 3d8c111 |
| T34 | b21823e |
| T37 | 4216c08 |
| T38 | 10272f7 |
| T40 | 94c940f |
| T46, T47, T48, R7 | 82feb6d |
| T49, T50, T51, T52 | 3051d3c |
| T53 | 5cec71e |
| R2 (full gate after R0–R7 fixes) | d3ef095 |
| T54, T55, T56, T57, T58, T59, T61, T63 | 86c797e |
| **T60, T62 (latest full gate)** | **d3dc56b** (LOG-SHA256 b8b50f50…53bf) |

Not gated here: T02b, T09-ENV (real-environment checks, optional post-install per user direction 2026-12-04), T30 (this task).

## 2. Test and mutation totals (`T60-gate.log`, sha d3dc56b, BUILD SUCCESS)

| Module | Tests | JaCoCo | PIT (DEFAULTS) |
|---|---|---|---|
| taskctl | 46 | all checks met | 184/184 killed, strength 100% |
| smg-db | 87 | all checks met | skipped: no production Java code (migrations only) |
| smg-app | 1288, 0 failures | all checks met | 3240/3240 killed, 0 without coverage, strength 100% (line 100%: the gate fails below it, as run 6 did at 6334/6336 before the T60 fix) |
| frontend (Vitest) | 265 in 27 files | statements 1007/1007, branches 259/259, functions 320/320, lines 918/918 | Stryker 1718 killed, 0 survived, 0 no-coverage = 100.00% |

## 3. Oracle

`oracle-it-evidence.txt`: `scripts/oracle-it-local.sh` on Oracle 23ai Free (`gvenzl/oracle-free:23-slim-faststart`), code `e08ff96` + readiness fix (`3051d3c`), BUILD SUCCESS. smg-db 84 run / 1 skipped (`MigrationTest` runtime-user grants: needs CREATE USER, verified by `docs/runbooks/oracle-it.md`); smg-app Oracle list 111/111 (SlotLeases, TaskEngine, JobService, Refresh, TaskWorkers, TaskEngineConcurrency, DeltaScheduler).
Caveat: production target is Oracle 19c; 19c itself has not been run (optional T02b).

## 4. GitLab 16–19

Fixtures `contracts/gitlab/majors/{16,17,18,19}`; tests `ingest/gitlab/GitLabMajorsTest::everyMajorGivesTheSameStoredShapeFromEitherEndpoint`, `extract/ChangeSetMajorsTest::everyMajorsDiffFilesGiveTheSameChangeSet`, `source/SourceConnectionTesterTest::everySupportedMajorPasses` (T50, gate 3051d3c). Token scopes `read_api` + `read_repository` (`docs/runbooks/gitlab.md`).

## 5. Qwen limits and context

- 2 connections, recovery (T51): `ai/QwenConnectionLimitTest` (fake server refuses a 3rd connection; two instances on one DB never exceed 2; 25 consecutive drops then completion), `ai/SlotLeasesTest::exactlyTwoSlotsAreHandedOutAndReleased`, `ai/QwenServiceTest::neverMoreThanTwoRequestsInFlight`.
- Bad responses recover (T64): INVALID_RESPONSE, REDIRECT, TLS and HTTP REJECTED (4xx other than the context-length 400) defer the task with the capped backoff and the visible reason `PRIMARY_BAD_RESPONSE <kind>` and succeed once the cause is fixed (`evidence/EvidenceAnalysisTaskTest::aBadResponseDefersTheTaskAndItSucceedsOnceTheCauseIsFixed`, `ai/FallbackRouterTest`). CONTEXT_LENGTH still halves the request, TRUNCATED and INTERRUPTED still end the call. An interrupted call keeps its slot through the cool-down (`ai/QwenConnectionLimitTest::anInterruptedCallKeepsItsSlotForTheCoolDown`).
- 235k budget (T52): `smg.ai.qwen.context-window-tokens=235000`, margin 0.05; `ai/QwenPropertiesTest::theInputBudgetIsWindowMinusOutputMinusRoundedUpMargin`, `evidence/ContextBudgetTest::aPartAboutThreeTimesTheBudgetIsSentInRequestsThatEachFit`, `evidence/BudgetTest` (13 tests).

## 6. Defects and security

| Review | Verdict | Sev-1/2 raised | Closed by (gated) |
|---|---|---|---|
| R0 | FAIL → PASS_WITH_FIXES | Sev1 1, Sev2 1 | R0-fix-a/c, R0 gate 2d5f6b8 |
| R1 | PASS_WITH_FIXES | Sev2 1 | R1-fix-a/b, gate e3d2560 |
| R2 | FAIL | Sev1 1, Sev2 4 | R2-fix; R2 re-review 13/13 fixed |
| R2 re-review | PASS_WITH_FIXES | Sev2 1 (N1 forwarded headers) | T53 (gate 5cec71e); `application-prod.yml` now `${SERVER_FORWARD_HEADERS_STRATEGY:none}` |
| R3 | PASS_WITH_FIXES | Sev2 1 | R3-fix, gate 8027928 |
| R4 | PASS_WITH_FIXES | Sev2 3 | R4-fix, gate 8027928 |
| R5 | FAIL | Sev1 1, Sev2 3 | R5-fix, gate 49e3305 |
| R6 | PASS_WITH_FIXES | Sev2 4 | R6-fix, gate f085592 |
| R7 | PASS_WITH_FIXES | Sev2 3 | R7-fix, gate 82feb6d |

Open Sev-1/2: **none known** (every raised Sev-1/2 has a gated fix task; gates d3ef095 and later are after all of them). Security findings in these reviews (SSRF allowlist, lockout race, self-grant, CSRF, forwarded headers, secrets in logs) are closed the same way.
Security scans (T57, `docs/release/security.md`): gitleaks, Maven/npm CVE (Trivy DB), ZAP passive baseline; CSP Medium fixed in T63. Limits there: unauthenticated passive ZAP on the dev profile, ZAP not re-run after T63, TLS/HSTS not reviewed. No new Sev-1/2 review has run since R7; R8 is the final review.

## 7. Known limits carried to R8

- T52: a deferral part-way re-sends answered slices on retry; request count is unbounded for huge diffs; admin-saved AI configs keep the base context window.
- T50: GitLab endpoint version facts recorded from memory (docs.gitlab.com unreachable); confidence medium for `/diffs` 15.7+, `/changes` deprecation, `/approvals` 16–19.
- SonarQube verified only against fixtures (`contracts/sonarqube/`), never a live server.
- Qwen and CPU fallback verified only against fakes/fixtures. The PR-F051 capacity benchmark exists (T58) but has not run against a real Qwen; benchmark replies are not validated, concurrent benchmarks are not refused, POST returns 200.
- `Extractor` uses a 4 chars/token shortcut until the benchmark measures the real ratio.
- R7-fix #2 shortcut: export model versions are not filtered by as-of.
- T54: secret/PII detection is a regex heuristic; 5 `@Scheduled` jobs are not behaviour-tested.
- T55: filters take numeric ids; the project filter ignores Sonar-only evidence.
- T56: the reuse estimate may overstate reuse; the sessions list is capped at 500.
- T60: calibration reports precision, attribution and within-one with Wilson 95% intervals; recall and class imbalance are not reported; the pilot corpus is user-owned.
- T63: CSP keeps `style-src 'unsafe-inline'`.
- Traceability: 93 full, 8 partial, 0 gaps (`docs/release/traceability.md`); partials need the pilot, the real environment or production load.
- Oracle 23ai evidence (§3) predates migrations V36, V38 and V39; re-run `scripts/oracle-it-local.sh` after install (R8 #6).
- Second reviewer and SME adjudication are recorded by the first reviewer, not confirmed by the second user (R8 #5).
