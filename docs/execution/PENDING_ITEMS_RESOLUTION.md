# Pending Items Resolution (pre-kickoff)

Status: PLAN ONLY. Development is not started and not authorized.
Date: 2026-11-30. Companion to `AGENT_LEAD_EXECUTION_PLAN.md`.

---

## 1. Decisions already recorded from the user

| ID | Decision | Effect on plan |
|---|---|---|
| U-01 | Accuracy targets are **binding** release gates: accepted-claim precision ≥95%, attribution ≥98%, competency mapping ≥90%, zero accepted fabricated references, ≥85% of pilot scores within ±1 SME level | T30 cannot close without an SME-adjudicated labelled pilot corpus. This is a user/SME dependency (two reviewers + adjudicator, PRD §17.3). |
| U-02 | Performance targets are **binding**: read API p95 ≤2 s, command p95 ≤3 s, webhook acknowledgement p95 ≤1 s, 25 concurrent users (k6) | k6 suite in T30. Final numbers must be measured on your hardware (Windows i5/16 GB and OpenShift), not only in the cloud sandbox. |
| U-03 | Agent runtime = **Claude Code** (cloud) | Recovery via pushed Git ledger plus scheduled self-resume (plan §6 Option A). |
| U-04 | Webhooks = **yes**, with provision to test in your environment after development | See §4. |
| U-05 | Stack: Java 21, Spring Boot 4, local cache, Oracle (prod), H2 (dev + unit tests) | See §5. |
| U-06 | Unit test coverage = 100%, mutation coverage = 100% | See §6. Gates enforced in CI from T01. |
| U-07 | Ponytail must be evaluated by POC before kickoff | See §8. |

---

## 2. CR-01 to CR-12 explained (PRD §16, DRD §35)

An independent design review of v1 produced 12 change requests (CRs). The documents mark them [R2]: *recommended, not approved*. Where a CR conflicts with a confirmed discovery answer (Q1–Q75), the discovery answer stays binding until you decide. They affect what we build, so each needs accept or defer.

| CR | Problem found | What the CR changes | Recommendation |
|---|---|---|---|
| CR-01 | Qwen capacity was assumed from "235K context / 2 slots", not measured | Analyse per **merge request**, not per commit or file. Filter trivial and generated changes deterministically before AI. Benchmark real latency first (P0). | **Accept.** This is what makes the Qwen time in §3 feasible. |
| CR-02 | A small CPU model on a Core i5 cannot defend deep skill claims | Local fallback model may only **triage** (classify, filter) by default. Competency claims need Qwen or a fallback that passes a qualification benchmark. | **Accept, configurable.** Conflicts with Q37/Q68 (broader fallback). I build the fallback authority as a setting, shipped as triage-only, so Q37/Q68 can be switched on if a benchmark later qualifies the model. |
| CR-03 | Checking that a cited file/line exists does not prove the AI's claim is true | Typed claim validators (for example "uses Kafka manual offset commit" is checked against the actual code), plus a labelled calibration set with measured precision | **Accept.** Required to meet your binding ≥95% precision (U-01). |
| CR-04 | Squash, rebase, cherry-pick and missing author emails break attribution | GitLab API plus temporary shallow Git checkout when diffs are truncated. Attribution carries a confidence value. Ambiguous authors are never silently credited. | **Accept.** Required for ≥98% attribution (U-01). |
| CR-05 | SonarQube editions differ (Community lacks branch/MR analysis; issue "author" is not reliable) | Detect the server's capabilities at runtime; never invent per-developer Sonar metrics | **Accept.** |
| CR-06 | The 0–10 scale had no defined meaning; "AI-written code detection" is not credible | Fixed level descriptors 0–10 (PRD §17.1) and per-technology indicators. Exclude only clearly generated/vendor files, no style-based AI detection. | **Accept.** |
| CR-07 | Changing a scoring weight would force re-running the AI (expensive) | Five separate layers: source → observation → mapping → score → snapshot, each with its own version and fingerprint. A weight-only change causes zero Qwen calls. | **Accept.** Large Qwen-time saving over the product's life. |
| CR-08 | "Current profile" was ambiguous; runs could stay provisional forever | One canonical org-wide profile plus labelled scoped views. Separate run, publication, evidence and official-rating states. Explicit run-completion rules. | **Accept.** |
| CR-09 | Desktop and OpenShift sharing one Oracle queue; Qwen model identity unverified; plaintext HTTP to Qwen | One active execution domain per Oracle schema. Verify the Qwen model ID. TLS (or a secure proxy) to Qwen. | **Accept.** You must still provide the TLS path or sign a risk exception (D-06). |
| CR-10 | Indefinite retention of operational events grows Oracle without limit and raises employee-privacy risk | Retention tiers and compaction of operational events after HR/legal review | **Defer.** It conflicts with Q70 (indefinite retention) and needs HR/legal. I design partition-friendly tables so it can be added later without migration pain. |
| CR-11 | Code-only evidence is biased against architects, leads, reviewers and new joiners | Show role applicability and coverage limits. "Insufficient evidence" is never ranked as low skill. Manager-mediated correction workflow. | **Accept.** |
| CR-12 | Building everything before anything works end to end is risky | Phased delivery with an early vertical slice. **Full scope is still delivered.** | **Accept.** Already reflected in the DAG (M1 at T24). |

Proposed answer: accept CR-01, 03, 04, 05, 06, 07, 08, 09, 11, 12. Accept CR-02 as a configurable setting with a triage-only default. Defer CR-10.

---

## 3. How long Qwen needs to complete an assessment

Formula (PRD §18.1):

`time ≈ MRs × eligible_fraction × calls_per_MR × latency ÷ (2 slots × utilisation)`, plus ~10% for retries and roll-up calls.

Inputs: ~20,000 historical MRs (PRD §18.1 scenario), 2 global slots, 70% utilisation (the Qwen server is shared). The latency per call is **unknown until P0 measures it** (V2-O02).

Rough latency model for a 235B-class model: input 6–15K tokens per MR (diff + context), output 0.8–1.5K tokens of structured JSON. That gives roughly 25–60 s per call, dominated by output generation.

| Scenario | Eligible after filters | Calls per MR | Latency | Full-history baseline |
|---|---|---|---|---|
| Optimistic | 30% | 1.2 | 25 s | **~1.6 days** |
| Expected | 50% | 1.3 | 45 s | **~5.3 days** |
| Pessimistic | 80% | 1.5 | 60 s | **~13 days** |

Times run continuously, 24×7. The baseline is a one-time cost, and it resumes from checkpoints if interrupted (PR-F016).

Ways to shorten it:
- Choose a 12-month baseline instead of all history (PR-F009). This roughly halves the time, depending on how MRs are spread over time.
- The deterministic filters (CR-01) are the biggest lever. Each 10% fewer eligible MRs saves ~1 day in the expected case.
- More Qwen slots: time scales inversely. The 2-slot limit is confirmed [C], so this needs your infrastructure team.

**After the baseline (daily delta):** if 20,000 MRs span about 2 years (~27 MRs/day), the expected case is about **10 minutes of Qwen time per day**. Targeted on-demand refreshes for one developer typically take minutes.

**CPU fallback** (Core i5, quantized small model): roughly 10–50× slower and triage-only (CR-02). It keeps filtering moving during a Qwen outage; it is not a substitute for the baseline.

**Confidence:** low until P0. The first agent deliverable that touches Qwen (T02a fixtures, then T02b on your network) includes a benchmark script that measures real latency on ~50 representative MRs and recomputes this table.

---

## 4. Webhooks: built in, verifiable later in your environment

Built during development:
1. Endpoint following GitLab's webhook contract:
   - `X-Gitlab-Token` secret, compared in constant time.
   - `X-Gitlab-Event-UUID` for idempotency.
   - Durable inbox table: acknowledge first (≤1 s p95, U-02), process asynchronously.
   - All 7 supported event families.
2. Recorded payload fixtures for every event type, built from GitLab's documented schemas.
3. `webhook-simulator`: a CLI/test tool that replays fixtures with valid and invalid tokens, duplicates, out-of-order delivery and bursts.
4. Missed webhooks are safe: scheduled delta sync (PR-F012) reconciles from cursors, so a lost webhook never loses evidence.

Provided for your environment (task **T09-ENV**, status `EXTERNAL_WAIT` until development is done):
- Runbook: create the webhook on a test GitLab project, set the secret alias, and the network/firewall path from GitLab to the app.
- `verify-webhooks` script: triggers a push, MR, note and pipeline event on the test project, then asserts each event was received, deduplicated, processed, and matches what delta sync sees.
- Pass/fail report template, attached to T30 release evidence.

---

## 5. Technology stack and "pilot technologies"

### 5.1 Application stack (your decision)

| Layer | Choice | Note |
|---|---|---|
| Language | Java 21 | Available here (OpenJDK 21.0.13). |
| Backend | Spring Boot 4.x (Spring Framework 7, Jakarta EE 11) | Exact patch version pinned at T01. |
| Cache | **Caffeine** via Spring Cache (in-process, no server) | Runs locally on Windows and in each OpenShift pod. Only immutable, versioned data is cached (taxonomy versions, methodology versions, snapshots), so no cross-pod invalidation is needed. No Redis. |
| Database | Oracle 19c (production), H2 in Oracle compatibility mode (dev + unit tests) | Flyway migrations written in an Oracle/H2-compatible subset. **Risk:** H2 does not reproduce Oracle row locking, SKIP LOCKED leases or the optimizer. Lease and concurrency code (T12) gets a separate integration-test profile run against real Oracle (your 19c, or an Oracle Free container on your laptop) before T30. |
| Frontend | Angular (current LTS) | Per PRD/DRD. |
| Tests | JUnit 5, Mockito, jqwik, JaCoCo, PIT; Vitest + Stryker (Angular); Playwright; k6 | |

### 5.2 What "pilot technologies" means

This is about the system's **content**, not how we build it. The application assesses developers' skills in technologies such as Kafka, Spring Boot, Angular and Oracle. Each assessed technology needs its own competency indicators, score anchors and validators, defined with SMEs (PRD §17.1, CR-06). The documents (PRD §21 P1, DRD §16) recommend starting the pilot with **2–3 technologies your developers actually use**, proving accuracy on those, then adding more as data (no code change).

**Needed from you:** which 2–3 technologies the pilot should assess first. Suggestion, if you have no preference: **Java/Spring Boot, Angular, Oracle SQL**, since the PRD already sketches their indicators.

---

## 6. 100% unit coverage and 100% mutation coverage

Accepted as a CI gate from the first commit:
- **Backend:** JaCoCo 100% line + 100% branch; PIT 100% mutation score + 100% test strength. `mvn verify` fails otherwise.
- **Frontend:** Vitest coverage 100% (lines, branches, functions, statements); Stryker mutation score 100%.

Honest caveats:
1. **Equivalent mutants.** Some mutations do not change behaviour (for example `i < n` vs `i != n` in certain loops), so no test can kill them. To reach 100%, the code is rewritten to remove the equivalent form. A mutant is excluded only via a reviewed `mutation-exclusions` list, with a reason for each entry, approved by the phase reviewer. You will see that list at every phase review.
2. **Scope.** Coverage counts all hand-written code. Proposed exclusions from *measurement*, not from testing: generated OpenAPI clients/DTOs, the Spring Boot `main` class, and Flyway SQL (tested by migration tests instead). Tell me if you want zero exclusions.
3. **Cost.** Mutation testing multiplies test runtime, and closing the last surviving mutants takes agent time. The POC in §8 measures this. Mitigation: PIT runs incrementally on changed classes per task, and the full run happens nightly and at phase end.
4. 100% coverage does not prove correctness. It complements, not replaces, contract tests, Oracle integration tests, E2E tests and the accuracy pilot.

---

## 7. Headroom (verified from github.com/chopratejas/headroom)

What it is: a local context-compression proxy (Rust/Python, Apache-2.0). It is installed with `pip install "headroom-ai[proxy]"` and attached with `headroom wrap claude` or `headroom wrap codex`. Those commands start a local proxy and point the agent's base URL at it. It compresses tool output, logs, files and history, caches originals locally ("CCR"), and lets the model retrieve the full text. It supports subscription (OAuth) logins.

Findings:
1. **It cannot be used in this cloud session.** The Claude Code cloud agent's model traffic does not pass through a proxy we can insert. Headroom only works where you launch the CLI yourself (your laptop). Since we chose Claude Code cloud (U-03), it would not reduce tokens for the main development run.
2. **Its own repository flags subscription risk.** The maintainers' `REALIGNMENT/00-overview.md` lists "`X-Headroom-*` request headers leak upstream, plus `anthropic-beta` mutation … fingerprint-class **subscription-revocation risks**". It also lists "5 top-tier cache-killer bugs" (prompt-cache misses *increase* cost). These may be partly fixed in later releases, but they are exactly the risks for a subscription account.
3. Telemetry is on by default (anonymous counters). Disable it with `HEADROOM_TELEMETRY=off`.
4. It rewrites requests and responses, which is a correctness and confidentiality concern for an agent editing source code.

**Recommendation: do not use Headroom for this project.** Native token discipline (plan §8) and Ponytail (if the POC supports it) cover the same goal without the account risk. If you still want it on the laptop later, it needs an isolated A/B test with telemetry off, on a non-critical task.

---

## 8. Ponytail POC

See the results section appended below.

### 8.1 POC design
- **Task:** GitLab webhook intake core (`poc-ponytail/SPEC.md`), directly relevant to T09. It covers auth with constant-time compare, event allow-list, idempotency with TTL, bounded eviction and thread safety.
- **Two identical implementation agents:** same model (Sonnet), same brief, same pom. The only difference: one agent first loaded Ponytail's `SKILL.md` at level `full`.
- **Hard gate for both:** `mvn verify` with JaCoCo 100% line + branch and PIT 100% mutation score + 100% test strength (your U-06 standard).
- **Independent check by the lead:** reran `mvn verify`, confirmed the pom was untouched, and ran a **hidden acceptance test** (11 tests, including TTL boundary, eviction order and 50 rounds of 16-thread races) that neither agent saw.

### 8.2 Results (verified by the lead, not self-reported)

| Metric | Without Ponytail | With Ponytail | Difference |
|---|---|---|---|
| `mvn verify` (100% line/branch, 100% mutation) | PASS (33/33 mutants killed) | PASS (34/34 mutants killed) | equal |
| Hidden acceptance test (11 tests) | PASS | PASS | equal |
| Production code (non-blank, non-comment lines) | 80 | 66 | **−17.5%** |
| Test code lines | 170 | 128 | **−25%** |
| Agent tokens used | 90,225 | 84,918 | **−5.9%** |
| Wall time | 112 s | 80 s | **−28%** |
| Tool calls | 10 | 9 | −1 |

Code review:
- Both are correct and secure (`MessageDigest.isEqual` constant-time compare, validation intact).
- Ponytail used the JDK idiom (`LinkedHashMap.removeEldestEntry`) instead of a hand-written eviction loop. That is genuinely simpler.
- One trade-off to watch: Ponytail synchronised the whole `receive` method, while the baseline locked only the dedupe step. That is fine here, but on hot paths with binding p95 targets (U-02), reviewers must check that "simplest" does not serialise work unnecessarily.

### 8.3 Interpretation
- This is **one run per arm (n=1)**. LLM runs vary, so the numbers show a direction, not a measured average. The direction matches Ponytail's own claims (less code, less time, no loss of correctness), but the token saving here (~6%) is far below its advertised −45%. Most of a small task's tokens are fixed overhead: reading the spec, Maven output, the system prompt.
- 100% coverage + 100% mutation did **not** fight with Ponytail. Less code meant fewer mutants to kill and fewer tests to write.
- Calibration for estimation: a ~70-line component with full test and mutation gates cost **~85–90K tokens and ~1.5–2 minutes** of agent time.

### 8.4 Recommendation
**Adopt Ponytail at level `full` for implementation agents only (A, B, C). Keep it off for the lead and the reviewers.**
- In Claude Code cloud, it is vendored as a project skill (`.claude/skills/ponytail/SKILL.md`, MIT licence kept) instead of a plugin. It is then loaded only when an implementation brief says so, never globally.
- Reviewers may run a `ponytail-review`-style pass as a secondary check, never instead of correctness/security review.
- Optional: 2 more repetitions per arm (~350K tokens) to firm up the numbers before kickoff.

---

## 9. Delivery estimate with Claude Code

### 9.1 Basis
- DAG: 30 tasks plus reviews, 135 effort points, critical path 86 points.
- Expected size: ~35–45K lines of Java and ~20–30K lines of Angular/TypeScript, plus roughly 1.5–2× that in tests, at 100% coverage and 100% mutation.
- That is about **300–400 agent work units** of ~150–250 lines each.
- POC calibration: a 70-line unit cost ~85–90K tokens. Real units in a large repo carry more context, so I assume **~150–250K tokens per unit** including fix cycles. Reviews and the lead add ~20%.
- Total: on the order of **60–110 million tokens** over the project.

### 9.2 The real constraint is your subscription usage limit, not agent speed
Unconstrained, 3 parallel agents could finish the code in ~2–3 weeks of continuous running. On a subscription, usage windows and weekly caps will throttle that, and I cannot see your plan's limits from here. So the estimate is a range, re-measured after week 1 from the actual burn rate.

### 9.3 Estimate (kickoff assumed ~2 December 2026)

| Milestone | What it means | Estimated date | Depends on you? |
|---|---|---|---|
| P0–P1 done | Repo, CI with 100%/100% gates, Oracle/H2 schema, auth/RBAC, Angular shell | ~2nd week Dec 2026 | No (T02b real-env check runs in parallel) |
| M1 thin slice (T24) | Evidence → AI observation → score/ECI → snapshot → UI drill-down, on fixtures | ~early Jan 2027 | Pilot technologies (D-03) |
| Code complete (T01–T29) | All PRD features, webhooks, packaging, all automated tests green | **mid-Jan to early Feb 2027** | No, apart from usage limits |
| Environment verification | T02b, T09-ENV webhooks, Oracle 19c lease tests, Windows/OpenShift smoke, k6 on your hardware | +1–2 weeks after code complete | **Yes:** your network, GitLab, Oracle |
| Accuracy pilot + sign-off (T30) | SME-labelled corpus, binding ≥95/98/90/±1 gates, 6 approvers | **late Feb to mid-Mar 2027** | **Yes:** SMEs and approvers |

**Confidence: low to medium.** The two largest risks are your usage limits (they move the code-complete date) and SME/environment availability (it moves the release date). I will publish a revised forecast after P1, using measured tokens per point.

---

## 10. Status of every pending item

| # | Item | Status |
|---|---|---|
| 1 | What CR-01–CR-12 are | **Answered** in §2. Your accept/defer still needed (proposal given). |
| 2 | First two findings are your decisions | **Recorded** as U-01/U-02, binding. |
| 3 | Qwen time for the assessment | **Answered** in §3 (expected ~5 days for the full-history baseline, ~10 min/day after). To be confirmed by the P0 benchmark. |
| 4 | Delivery estimate with Claude | **Answered** in §9. |
| 5 | Webhooks yes + test in your environment | **Planned** in §4 (T09 + T09-ENV). |
| 6 | Pilot technologies | **Explained** in §5.2. Your choice of 2–3 still needed. |
| 7 | Stack Java 21 / Spring Boot 4 / local cache / Oracle / H2 | **Accepted** in §5.1 (Caffeine; Oracle-only lease tests flagged). |
| 8 | 100% unit + 100% mutation coverage | **Accepted** in §6. Your call on the measurement-exclusion list (generated code, `main`, SQL). |
| 9 | Ponytail POC | **Done** in §8. Recommendation: adopt `full` for implementation agents only. |
| 10 | Headroom check | **Done** in §7. Recommendation: do not use. |

---

## 11. Final decisions (user, 2026-11-30): all pending items closed

| ID | Decision | Applied as |
|---|---|---|
| G0-CR | "Go with proposal" | **Accepted:** CR-01, 03, 04, 05, 06, 07, 08, 09, 11, 12. **Accepted as a configurable setting:** CR-02 (fallback authority default = triage-only). **Deferred:** CR-10 (Q70 indefinite retention stays binding). |
| U-05 (confirmed) | Java 21, Spring Boot 4, local cache / in-memory store where required, latest Angular, H2 for development mode and all test execution, Oracle for production | Caffeine in-process cache. Angular = latest stable major at T01, pinned. H2 Oracle-mode profile `dev`/`test`, Oracle profile `prod`. Oracle-only behaviour (row locks, SKIP LOCKED leases) is verified on real Oracle in T29/T30 before production. |
| D-03 | Pilot assessed technologies: not separately specified | **Default applied:** the pilot assesses developers on **Java/Spring Boot, Angular and Oracle SQL**, matching your own stack. This is taxonomy data, changeable at any time without code changes. |
| U-06 (closed) | Coverage exclusions: not separately specified | **Strict default applied:** 100% line/branch (JaCoCo) and 100% mutation (PIT) on *all hand-written Java*, including the Spring Boot `main` class (covered by a startup test). Only machine-generated code (OpenAPI-generated sources) is excluded from measurement. SQL migrations are not Java and are tested by migration tests. Frontend: 100% Vitest coverage + 100% Stryker mutation on all hand-written TypeScript. |
| U-07 | **Ponytail by default for all agents** (lead, implementers, reviewers) | Vendored at T01 as project skill `.claude/skills/ponytail/SKILL.md` (MIT licence retained), level `full`. `CLAUDE.md` instructs every session and agent to apply it. Guardrail in `CLAUDE.md`: for reviewers, Ponytail applies to *their own output* (concise findings, minimal suggested fixes). It never reduces review depth, security checks, test/mutation gates or PRD/DRD traceability checks. Ponytail's own rule "never cut validation, security, error handling" is restated there. |
| U-08 | Headroom | Not used (§7). |

### Pending items status: **ALL CLOSED.** Development remains NOT STARTED until explicit kickoff approval.

## 12. Additional binding decisions (user, 2026-11-30)

| ID | Decision | Applied as |
|---|---|---|
| U-06a | 100% unit-test coverage and 100% mutation coverage are mandatory for **every author**: lead agent, implementation agents, reviewers making fixes, and humans. No exemptions. | CI gate on every merge to the integration branch; a red gate blocks merge regardless of author. Applies to tooling too: `taskctl` is written in **Java 21** as a small Maven module (`tools/taskctl`) under the same JaCoCo 100% / PIT 100% gates, not in Python, so there is one toolchain and one standard. The lead has no bypass, and `taskctl complete` refuses tasks whose gate run is not green. |
| D-06 | Qwen connection must support **both HTTPS and HTTP** | Config `smg.ai.qwen.base-url` (scheme decides the transport), with: HTTPS using a configurable truststore (internal CA), optional mTLS client certificate, and hostname verification on by default. HTTP is supported but requires the explicit flag `smg.ai.qwen.allow-plaintext-http=true`. Without the flag, startup fails with a clear message. When HTTP is active: a startup WARN log, an audit event, a persistent banner on UI-14 (AI/resource administration), a "transport: HTTP (plaintext)" label on the AI health endpoint, and a risk-exception note in the runbook (DRD §3.2/CR-09). Tests cover both transports, the missing-flag startup failure, certificate validation failure and mTLS. Credentials are never logged on either transport. |
| D-07 | Deployment targets: **both Windows machines and OpenShift**, both first-class | **Windows 11 (Core i5/16 GB):** executable Spring Boot JAR with bundled Angular assets, a Windows service wrapper, an install/upgrade/uninstall PowerShell script and runbook. **OpenShift:** container image (non-root, CPU-only), deployment manifests/Helm chart for API, optional worker and config, plus a runbook. CI builds both artifacts on every release candidate. A Windows CI runner runs the startup/smoke test. OpenShift manifests are validated and the image is built and scanned in CI; real-cluster smoke testing happens in your environment (EXTERNAL_WAIT, with T02b). Per accepted CR-09: if Windows and OpenShift run at the same time, each uses its **own Oracle schema** (one execution domain per schema), and this is enforced by a startup ownership check. |

All gates resolved. Remaining before development: **explicit kickoff approval only.**
