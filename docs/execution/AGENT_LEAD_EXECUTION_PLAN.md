# Skill Matrix Generator — Agent-Lead Execution Plan (review draft)

Status: PLAN ONLY. Development is not authorized. The PRD v2.0 and DRD v2.0 also say "Development authorization: NOT GRANTED".
Inputs: PRD v2.0 (PR-F001–F062, PR-N001–N015, AT-01–AT-22), DRD v2.0 (§16, §33, §35–§49), and the user's draft "Resilient Agentic Execution Plan".
Date: 2026-11-30

> **Revision 2 (2026-11-30): binding decisions override this plan where they differ.** See `PENDING_ITEMS_RESOLUTION.md` §1 and §11.
> - Runtime is Claude Code cloud.
> - CR proposal is accepted (CR-02 configurable, CR-10 deferred).
> - Accuracy and performance gates are **binding** (supersedes findings F1/F2 below).
> - Webhooks are in scope, with T09-ENV verification in your environment.
> - Stack: Java 21, Spring Boot 4, Caffeine, latest Angular, H2 for dev/test, Oracle for prod.
> - 100% coverage and 100% mutation, with generated code the only exclusion.
> - **Ponytail `full` applies to all agents** (supersedes §1/§2 "implementation agents only").
> - Headroom is excluded.
> - Gates G0, D-01, D-02 (configurable), D-03, D-04 (binding), D-05 (Q70 stays) and D-08 are resolved. D-06 (Qwen: both HTTPS and HTTP, HTTP behind an explicit flag) and D-07 (both Windows and OpenShift, first-class) are resolved in §12. The 100% coverage and mutation gate applies to every author, including the lead.

---

## 0. Review of the draft plan against the PRD and DRD

The draft's overall structure is sound: a small reusable agent team, a Git-tracked DAG, lead-only task creation, and phases P0–P8 that match DRD §16. The points below must be corrected before kickoff.

| # | Finding | Source | Correction |
|---|---|---|---|
| F1 | The plan states pilot accuracy targets (≥95% precision, ≥98% attribution, ±1 level ≥85%) as **mandatory** gates. The PRD says these are proposed [R2] targets that "must not silently become new binding release gates". The binding criterion is Q74 functional acceptance. | PRD §16.1, §17.3 | List them as **proposed targets, measured and reported**. They become binding only if you approve CR-03. |
| F2 | The performance gates (read p95 ≤2 s, command ≤3 s, webhook ≤1 s, k6 with 25 users) do not appear in either document. DEP-10 and PR-N003/N008 leave them open [O]. | PRD §8, §12 | Mark them as proposed defaults that you must approve, or replace them with your numbers. |
| F3 | T18 builds "CPU **triage-only** fallback". That is CR-02, which is unapproved and conflicts with confirmed Q37/Q68. | PRD §16.1, V2-O05 | T18 depends on decision **D-02**. Build a configurable fallback authority (triage-only or broader) and ship the approved default. |
| F4 | Several plan items rely on unapproved CRs: T09 webhooks (the PRD never mentions webhooks; it specifies scheduled and on-demand delta), T24 canonical projections (CR-08), T19 typed validators (CR-03/CR-07), and Git object retrieval (CR-04). | V2-O16 | Gate **G0**: you accept or defer CR-01–CR-12. Webhooks need an explicit yes, or they are removed and delta sync relies on cursors only. |
| F5 | T11 is called the "first end-to-end competency vertical slice", but it depends only on ingestion. Scoring (T21), ECI (T22) and snapshots (T24) come much later, so T11 cannot reach the DRD §16 slice (evidence → score/ECI → UI → snapshot). | DRD §16, §48 | Rename T11 to "Evidence vertical slice". Add milestone **M1 "Thin competency slice"** at T24 using visibly labelled experimental parameters. |
| F6 | Unnecessary edges lengthen the critical path. T12 (task engine) waits on T11. T16 (pure extraction) waits on T12. T17 (Qwen adapter) waits on T16. T29 (packaging skeleton) waits on all UI (T28). | — | Remove those edges. The critical path drops from **111 → 86 effort points (−23%)**. See §4. |
| F7 | T02 needs your on-prem GitLab, SonarQube, Qwen and Oracle 19c. No agent can reach these from a cloud sandbox, and probably not from Codex either unless the laptop is on the corporate network/VPN. | DEP-01..03, DEP-07 | Split T02. **T02a** builds contract fixtures from vendor API docs and is agent-doable. **T02b** is a real-environment verification run by you or with your machine attached. Only T17-live, T29 and T30 wait on T02b. |
| F8 | Oracle 19c locking, leases and SKIP LOCKED behaviour cannot be proven on H2. | DRD §5.4 | Run integration tests on an Oracle Free container (Testcontainers) and do final verification on your real 19c in T29/T30. Record the 19c ≠ 23ai differences as a risk. |
| F9 | The draft is written for Codex (AGENTS.md, reasoning effort, "3 active subagents"). This session runs in **Claude Code** (cloud). The mechanics differ, and the recovery story is *better* here (see §6). | — | The plan below covers both. Choose your runtime at kickoff (decision D-08). |
| F10 | Phase reviews (P0–P8) are not DAG nodes, so their cost and blocking effect are invisible. | — | Add R0–R8 as DAG nodes, each blocking its phase's DONE and T30 (not the next phase's tasks). |
| F11 | Scoring weights, sufficiency thresholds and ECI caps are open (V2-O15, DEP-05/06). | DRD §16.1 | T21/T22 ship with parameters labelled `EXPERIMENTAL` in data and UI. An SME-approved methodology version is a T30 prerequisite, not a coding blocker. |

---

## 1. Framework decision

| Tool | Decision | Reason |
|---|---|---|
| gstack | Optional, selective (QA, review, benchmarks) | Agreed with the draft. It does not own the task lifecycle. |
| ECC | **Not needed** | Overlaps with existing skills, review and memory, and adds context to every agent. |
| Ralph loop ("rofel") | **Not needed** | A blind repeat-until-done loop conflicts with the DAG, review gates and lead-only task creation. Our "loop" is `taskctl next` plus a scheduled resume (§6). |
| Ponytail | **Optional. Implementation agents only.** | Verified (github.com/DietrichGebert/ponytail): a prompt skill for Claude Code and Codex. It states it does not cut validation, security, error handling or accessibility. Its savings claims (−45% tokens, −53% code) are self-benchmarked, not independent. |
| Headroom | **Not for the first run** | Could not be verified: extraheadroom.com does not resolve from this sandbox. Per your own description it is a local request-rewriting proxy. A proxy that rewrites agent requests is a correctness and confidentiality risk for a system that handles source code, and it cannot be "asked" for by prompt. |

**Conclusion:** the whole build can be managed with the native agent runtime, Git, a small `taskctl` script (Python standard library only), and the existing Superpowers workflows. No orchestration framework is required.

---

## 2. How to make agents use Ponytail and Headroom (your pre-kickoff question)

### 2.1 Ponytail: install once, then scope it by role

Install from the official source only (the README warns about impostors).

Claude Code:
```
/plugin marketplace add DietrichGebert/ponytail
/plugin install ponytail@ponytail
```
Codex:
```
codex plugin marketplace add DietrichGebert/ponytail
codex plugin add ponytail@ponytail
```
Then, in Codex, open `/hooks`, trust its two lifecycle hooks, and start a new thread.

Ponytail is **on by default every session**. That would also affect the lead and the reviewers, which we do not want. So:

- Set the default level to `off` globally, with `PONYTAIL_DEFAULT_MODE=off` or `~/.config/ponytail/config.json`.
- The lead puts this line in **implementation briefs only** (Agents A/B/C):
  `Run "/ponytail lite" (Codex: "$ponytail:ponytail lite") before starting. Minimal-code rules never override: tests, validation, security, error handling, DB integrity, accessibility, audit, observability.`
- Reviewers can run `/ponytail-review` as a *secondary* check for over-engineering. It never replaces the correctness and security review.
- Use `lite` first. Escalate to `full` only if reviews show bloat. Never use `ultra` on this project: the domain (attribution, immutability, audit) punishes cleverness.

If you prefer no plugin, the same effect comes from the 6-line "Minimal-code policy" already in the draft, placed in `AGENTS.md` / `CLAUDE.md`. That costs ~100 tokens per agent and carries zero risk. **This is my recommendation for the first run.**

### 2.2 Headroom: configured by you, not requested from agents

A proxy works by redirecting the agent's API base URL, for example `OPENAI_BASE_URL` for Codex or `ANTHROPIC_BASE_URL` for Claude Code, to a local process. No prompt to an agent can turn it on, and agents must not configure it themselves. Before use, I would need you to confirm three things from its documentation:

1. Does it work with **subscription (OAuth) logins**, or only API keys? With your billing model this decides whether it is usable at all.
2. Does it alter tool calls, patches or file contents, or only compress prior context?
3. Does it send anything off-machine?

Only after an A/B run on one closed task (same task with and without the proxy, comparing diffs, test results and token counts) would it be enabled, and only for implementation agents. To let me read its docs from this session, allow `extraheadroom.com` in the environment network settings.

---

## 3. Agent organisation

| Agent | Scope | Lifetime | Model tier |
|---|---|---|---|
| **Lead** (this session) | DAG owner, architecture, contracts, integration, task creation, critical path, recovery, user updates | Whole project | Strongest |
| **A — Backend/platform** | Spring Boot, Oracle, connectors, orchestration, AI adapter, scoring, security | Reused per phase | Standard; strongest for T12, T17, T19, T21 |
| **B — Frontend/product** | Angular, UX, dashboards, reports, accessibility, Playwright | Reused per phase | Standard |
| **C — Test/deploy** | Fixtures, contract tests, performance, packaging, CI | Reused per phase | Efficient for fixtures and docs, standard otherwise |
| **R0–R8 phase reviewers** | Fresh reviewer per phase. Bounded package: phase contract, diff range, test output, acceptance evidence | One-shot | Strongest |
| **RF final reviewer** | Whole-product PRD/DRD traceability, security, release | One-shot | Strongest |

Total: 13 subagents, the same as the draft. At most 3 implementation agents run concurrently.

**Important resilience rule:** agent memory is disposable. "Reusing" Agent A saves tokens while it lives. After any restart, the agent is re-briefed from the Git ledger (task brief + last report + commit range), never from chat history. Recovery never depends on an agent remembering anything.

Model routing in each runtime:
- **Codex:** low reasoning for mechanical work, medium for normal work, high for T12/T17/T19/T21/reviews. Never xhigh or max unless a task has already failed at high.
- **Claude Code:** the Agent tool's model override. Haiku for fixtures, docs and mechanical edits; Sonnet for normal implementation; Opus for lead, hard tasks and reviewers.

Worktrees: each implementation agent works on its own branch `task/Txx-slug` in its own worktree. Only the lead merges to the integration branch, and only after tests pass.

---

## 4. Revised parent/child DAG

Root epic `SMG-000` → phases P0–P8 → tasks. A phase is DONE when all its tasks and its review node are DONE.

### 4.1 Gates (decisions by you, not agent work)

| Gate | Decision | Blocks |
|---|---|---|
| G0 | Kickoff approval, and accept/defer for each of CR-01–CR-12 (V2-O16) | T01 |
| D-01 | Webhooks in scope? (Not in the PRD) | T09 |
| D-02 | CPU fallback authority: triage-only (CR-02) or broader (Q37/Q68) | T18 |
| D-03 | Pilot technologies (2–3) and pilot repos | T20, T30 |
| D-04 | Performance/quality targets: binding or reported only (F1/F2) | T30 |
| D-05 | Retention: Q70 indefinite stays unless CR-10 is approved | T03 |
| D-06 | Qwen transport (TLS/proxy or risk exception) | T17-live |
| D-07 | Primary deployment target and one execution domain per schema (CR-09) | T29 |
| D-08 | Agent runtime: Claude Code cloud, or Codex on the laptop | T01 |

### 4.2 Tasks (changes from the draft in **bold**)

| ID | Parent | Depends on | Pts | Deliverable |
|---|---|---|---|---|
| T01 | P0 | G0, D-08 | 2 | Repo, CI skeleton, traceability matrix (PR-F → task → test), execution ledger, `taskctl` |
| **T02a** | P0 | T01 | 4 | Contract fixtures and capability matrix from GitLab, SonarQube and Qwen API docs (agent-doable) |
| **T02b** | P0 | T01 | ext | Real environment verification (Qwen model ID/contract, GitLab/Sonar versions, Oracle privileges). Run by you or on your attached machine. |
| T03 | P0 | T01, T02a, D-05 | 5 | Oracle logical/physical design, migrations (Flyway), threat model |
| T04 | P1 | T01, T03 | 4 | Spring Boot modular monolith, Angular shell, OpenAPI |
| T05 | P1 | T03, T04 | 5 | Local auth, sessions, RBAC, audit |
| T06 | P1 | T04, T05 | 4 | Source endpoints in UI, credential aliases |
| T07 | P2 | T02a, T03, T06 | 5 | GitLab discovery, evidence, revisions, cursors, delta |
| T08 | P2 | T02a, T03, T06 | 4 | Capability-adaptive SonarQube connector |
| T09 | P2 | T06, T07, T08, **D-01** | 5 | Webhook inbox (only if D-01 = yes) |
| T10 | P2 | T07, T08 | 4 | Identities, aliases, attribution, coverage |
| T11 | P2 | T05, T07, T08, T10 (**+T09 if in scope**) | 5 | **Evidence** vertical slice (renamed) |
| T12 | P3 | T03, T04 (**T11 removed**) | 5 | Oracle task DAG, leases, checkpoints, recovery |
| T13 | P3 | T12 | 4 | Shared-task dedupe, job controls |
| T14 | P3 | T12, T13 | 4 | Scheduler, targeted refresh, adaptive throttling |
| T15 | P3 | T12, T13, T14 | 4 | Outbox, SSE, REST polling, replay |
| T16 | P4 | T07, T08, T10 (**T12 removed**) | 5 | Deterministic extraction and filtering |
| T17 | P4 | T02a, T12 (**T16 removed**); live switch-on needs T02b, D-06 | 5 | Qwen adapter, global 2-slot semaphore, retry, breaker |
| T18 | P4 | T02a, T14, T17, **D-02** | 4 | CPU fallback with configurable authority |
| T19 | P4 | T10, T16, T17, T18 | 5 | Attribution, typed observations, validators, quarantine |
| T20 | P5 | T04, T05, **D-03** | 4 | Versioned taxonomy, role targets, Excel import/export, candidates |
| T21 | P5 | T19, T20 | 5 | Sufficiency and proficiency scoring (EXPERIMENTAL params) |
| T22 | P5 | T21 | 5 | ECI, explanations, methodology activation |
| T23 | P6 | T13, T15, T20, T21, T22 | 5 | Profiles, frozen scope, baseline, delta |
| T24 | P6 | T19, T21, T22, T23 | 5 | Publication, canonical projection, immutable snapshots → **milestone M1 thin competency slice** |
| T25 | P6 | T24 | 4 | Progression, backfill, corrections, human ratings |
| T26 | P7 | T15, T24, T25 | 5 | Dashboards, profiles, evidence UX |
| T27 | P7 | T20, T22, T24, T26 | 4 | Heatmaps, gaps, staffing, training |
| T28 | P7 | T05, T15, T20, T24, T26, T27 | 5 | Reports/exports, audit, users, ops UI |
| T29 | P8 | T04, T05, T14, T15 (**T28 removed**), D-07; final smoke needs T02b | 5 | Windows/OpenShift packaging and runbooks (skeleton early, finalised in T30) |
| T30 | P8 | T11, T18, T22, T25, T27, T28, T29, T02b, R0–R7, D-04 | 5 | Full test pass, pilot, release evidence, sign-off pack |
| R0–R8 | each P | all tasks of that phase | 1 each | Independent phase review |

### 4.3 Critical path (computed, effort points)

- Draft DAG: **111 pts**. Critical chain: T01→T02→T03→T04→T05→T06→T07→T09→T11→T12→T16→T17→T18→T19→T21→T22→T23→T24→T25→T26→T27→T28→T29→T30
- Revised DAG: **86 pts**. Critical chain: T01→T02a→T03→T04→T05→T06→T07→T10→T16→T19→T21→T22→T23→T24→T25→T26→T27→T28→T30
- The largest float is T20 (taxonomy) and T15, which makes them good parallel fillers for Agent B and Agent C.
- External critical risk: **T02b**. If your environment verification slips, T30 slips, whatever the agents do.

Points are relative effort, not days. Per DRD §33, no date estimate is defensible until P0 measures real API and model throughput.

---

## 5. Task system (`docs/execution/`)

Files: `task-graph.yaml`, `progress.md` (append-only), `decisions.md`, `reports/Txx.md`, `briefs/Txx.md`, `scripts/taskctl` (Python stdlib).

Task record: the draft schema, plus `lease_expires_at`, `worktree`, `branch`, `brief`, `report`, `gates`.

Statuses: `BLOCKED → READY → RUNNING → TESTING → REVIEW → (FIXING →) DONE`, plus `RECOVERING`, `FAILED`, `DEFERRED_WITH_REASON`, `CANCELLED`, `EXTERNAL_WAIT`.

`taskctl` commands: `validate` (links, cycles, orphan tasks, gate refs), `next`, `critical-path` (CPM with ES/LS/float), `claim`, `heartbeat`, `status`, `complete <sha>`, `add-child`, `recover`, `report` (one-screen summary).

Rules:
- Only the lead writes `task-graph.yaml`. Agents write only their own `reports/Txx.md`.
- `complete` is refused unless the commit exists, is reachable from the task branch, and the recorded test command exited 0.
- Every DAG change re-runs `validate` and `critical-path` and is committed with message `dag: <change>`.

New-task protocol: the agent adds `NEW_TASK_REQUEST` to its report (reason, proposed parent, dependencies, blocking impact, acceptance evidence, points) and stops only the affected part. The lead decides whether to absorb it or create `T31+`, runs `add-child`, validates, recalculates the critical path, and tells you if the new task lands on the critical path.

---

## 6. Resilience and recovery (laptop sleep or shutdown)

### Option A: Claude Code cloud session (this session) — recommended
- Agents run in Anthropic's cloud container, not on your laptop. **Laptop sleep or shutdown does not stop work in progress.**
- The container is ephemeral. Every meaningful unit is committed **and pushed** to `claude/...` / `task/*` branches, so nothing is lost if the container is recycled.
- Self-resume: a **scheduled task** fires every 2–3 hours into this session (or a fresh session). It runs `taskctl recover && taskctl next` and continues the next READY task. No action from you is needed.
- Limitation: cloud agents cannot reach your on-prem GitLab, Sonar, Qwen or Oracle (T02b, live smoke tests). Those wait in `EXTERNAL_WAIT` until you run them or attach your machine.

### Option B: Codex on the laptop (your draft)
- Nothing runs while the laptop is asleep or off; that is unavoidable. Recovery is automatic only once Codex is reopened.
- Use the same ledger and `taskctl recover`. Put the resume procedure in `AGENTS.md` so the first prompt after wake can simply be "resume".

### Recovery procedure (both runtimes)
1. Read `AGENTS.md`/`CLAUDE.md` and `docs/execution/progress.md` (last 30 lines only).
2. Run `taskctl recover`: any RUNNING task with an expired lease (heartbeat older than 30 min) becomes RECOVERING.
3. For each RECOVERING task: check out its branch or worktree, commit any WIP as `wip(Txx): recovered`, run its focused tests, and re-brief an agent from the brief, the report and the commit range.
4. Recompute the critical path and continue with READY tasks.
5. If a task fails recovery twice, mark it FAILED and notify you. Never loop.

---

## 7. Progress reporting

Agent → lead, at each milestone in the draft (accepted, context done, failing tests, implementation, focused tests, regression, report, blocker, review, fixes, done), using the draft's ≤250-word format.

The lead verifies every claim against `git log` and the actual test exit code before updating the DAG. An agent's statement alone never changes a status to DONE.

Lead → you, only on: task DONE, phase review result, blocker, new critical-path task, gate needed, or final completion. Each update is ≤10 lines: done / next / critical path / blockers / decisions needed. In Option A, updates also land in `progress.md`, so you can read them from the Claude app.

---

## 8. Token discipline (subscription billing)

Keep the draft's TOKEN DISCIPLINE block, plus:
- The PRD and DRD are distilled **once** by the lead into `docs/spec/` (requirements index + per-phase contract). Agents read only their phase contract, never the 190 KB source documents.
- Briefs are ≤60 lines and reference file paths, not pasted content.
- Test output is piped to files. Agents report counts and the first failure only.
- Reviewers get `git diff base..head --stat` plus targeted hunks, not whole files.
- The lead does not poll agents. It waits for completion notifications.
- Scheduled resume interval is 2–3 hours, not minutes.
- Cheapest capable model by default (§3). Escalate only after evidence of failure.

---

## 9. Testing and sign-off

Test layers as in the draft (JUnit/Mockito/jqwik, Testcontainers Oracle, Angular tests, contract fixtures, Playwright, fault injection, ZAP/SBOM/secret scans, k6, deployment smoke tests). Each PR-F requirement and each AT-01–AT-22 case maps to at least one automated test in the traceability matrix. T30 cannot close with an unmapped mandatory requirement.

Binding release criteria (per PRD §13): functional acceptance of core capabilities, a representative pilot, and sampled review of scores, explanations and attribution, plus no open Sev-1/2 defect and no unresolved critical/high security finding. Accuracy and performance numbers are **reported** against the proposed targets, and become binding only per D-04.

Production approvals: Product Owner, Technical Lead, QA, Security, DBA/Platform, Assessment SME.

---

## 10. What I need from you before kickoff

1. G0: approve kickoff, and give accept/defer for CR-01–CR-12. If unsure, "accept CR-01, 03, 04, 05, 06, 07, 08, 09, 11, 12; defer CR-02 and CR-10 pending decision" matches the documents' own precedence rules.
2. D-08: Claude Code cloud (recommended for resilience) or Codex on the laptop.
3. D-01: webhooks yes/no.
4. D-03: 2–3 pilot technologies (for example Spring Boot, Angular, Oracle).
5. Ponytail: plugin (lite, implementation agents only) or policy text only (recommended).
6. Headroom: excluded for now, or allow `extraheadroom.com` so its docs can be verified first.

Suggested kickoff wording:
> "Approve development kickoff under the revised agent-lead DAG plan (86-pt critical path), runtime = <Claude Code cloud | Codex laptop>, CR decisions = <…>, webhooks = <yes|no>, pilot technologies = <…>, Ponytail = <off | lite for implementers>, Headroom = excluded."
