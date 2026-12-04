# Release evidence (T30)

All paths are under `docs/execution/reports/` unless stated. Collected 2026-12-04 on branch base `a858dc2`.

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
| **R2 (latest full gate)** | **d3ef095** (LOG-SHA256 8d4e4041…aaf) |

Not gated here: T02b, T09-ENV (real-environment checks, optional post-install per user direction 2026-12-04), T30 (this task).

## 2. Test and mutation totals (`R2-gate.log`, sha d3ef095, BUILD SUCCESS)

| Module | Tests | JaCoCo | PIT (DEFAULTS) |
|---|---|---|---|
| taskctl | 46 | all checks met | 184/184 killed, line 303/303, strength 100% |
| smg-db | 84 | all checks met | skipped: no production Java code (migrations only) |
| smg-app | 1241, 0 failures | all checks met | 3034/3034 killed, line 5994/5994, strength 100% |
| frontend (Vitest) | 246 in 27 files | statements 921/921, branches 239/239, functions 291/291, lines 842/842 | Stryker 1547 killed, 0 survived = 100.00% |

## 3. Oracle

`oracle-it-evidence.txt`: `scripts/oracle-it-local.sh` on Oracle 23ai Free (`gvenzl/oracle-free:23-slim-faststart`), code `e08ff96` + readiness fix (`3051d3c`), BUILD SUCCESS. smg-db 84 run / 1 skipped (`MigrationTest` runtime-user grants: needs CREATE USER, verified by `docs/runbooks/oracle-it.md`); smg-app Oracle list 111/111 (SlotLeases, TaskEngine, JobService, Refresh, TaskWorkers, TaskEngineConcurrency, DeltaScheduler).
Caveat: production target is Oracle 19c; 19c itself has not been run (optional T02b).

## 4. GitLab 16–19

Fixtures `contracts/gitlab/majors/{16,17,18,19}`; tests `ingest/gitlab/GitLabMajorsTest::everyMajorGivesTheSameStoredShapeFromEitherEndpoint`, `extract/ChangeSetMajorsTest::everyMajorsDiffFilesGiveTheSameChangeSet`, `source/SourceConnectionTesterTest::everySupportedMajorPasses` (T50, gate 3051d3c). Token scopes `read_api` + `read_repository` (`docs/runbooks/gitlab.md`).

## 5. Qwen limits and context

- 2 connections, recovery (T51): `ai/QwenConnectionLimitTest` (fake server refuses a 3rd connection; two instances on one DB never exceed 2; 25 consecutive drops then completion), `ai/SlotLeasesTest::exactlyTwoSlotsAreHandedOutAndReleased`, `ai/QwenServiceTest::neverMoreThanTwoRequestsInFlight`.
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

Open Sev-1/2: **none known** (every raised Sev-1/2 has a gated fix task; R2 full gate d3ef095 is after all of them). Security findings in these reviews (SSRF allowlist, lockout race, self-grant, CSRF, forwarded headers, secrets in logs) are closed the same way.
Not done: no ZAP/DAST, SBOM/dependency CVE scan, or secret scan was run (plan §9 test layers). Security criterion therefore rests on static review only.

## 7. Known limits carried to R8

- T52: a deferral part-way re-sends answered slices on retry; request count is unbounded for huge diffs; admin-saved AI configs keep the base context window.
- T50: GitLab endpoint version facts recorded from memory (docs.gitlab.com unreachable); confidence medium for `/diffs` 15.7+, `/changes` deprecation, `/approvals` 16–19.
- SonarQube verified only against fixtures (`contracts/sonarqube/`), never a live server.
- Qwen and CPU fallback verified only against fakes/fixtures; capacity benchmark not run (PR-F051).
- `Extractor` uses a 4 chars/token shortcut until the P0 benchmark measures the real ratio.
- R7-fix #2 shortcut: export model versions are not filtered by as-of.
- Traceability gaps and partials: `docs/release/traceability.md` (6 gaps, 9 partials).
