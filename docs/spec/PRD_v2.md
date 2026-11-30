#Heading1 Developer Skills Assessment & Engineering Competency Intelligence System
#Heading2 Product Requirements Document (PRD) — Version 2.0 (review draft)
Status: Comprehensive v2 review draft incorporating independent Claude review and 12 tracked design change requests; discovery Q1–Q75 complete. Changes denoted [R2] require approval before superseding [C].Updated: 30 November 2026; source baseline 20 November 2026Classification: Internal — developer assessment and engineering management information.Development authorization: NOT GRANTED. No implementation code, database DDL or project scaffolding is authorized.Decision notation: [C] confirmed discovery decision; [P] proposed product behavior to review; [V] verification needed; [O] open design/parameter. Statements without a marker in a confirmed requirement table inherit the table’s stated status.
#Heading2 1. Product charter
#Heading3 1.1 Vision [C]
Build an on-premises, management-only system that identifies actual technical capabilities demonstrated by engineers through their work in self-managed GitLab and SonarQube. It must translate source-backed contributions into technology- and competency-level advisory proficiency ratings (0–10) and an independent Evidence Confidence Index (ECI, 0–100). The product must explain every defensible rating, support longitudinal skill progression and role gaps, and help management with staffing and development decisions without mistaking raw activity counts for engineering capability.
#Heading3 1.2 Problem statement
Existing skill inventories often depend on manual self-declaration, uneven managerial ratings, or proxy metrics such as number of commits. Those sources do not consistently establish implementation depth, correctness, testing, security, contribution attribution or evidence recency. At the same time, repeated full analysis of hundreds of repositories would consume unnecessary CPU, network and scarce AI API capacity. The product must address both assessment validity and operational efficiency.
#Heading3 1.3 Product outcomes
Reveal which technologies and granular competencies have been demonstrated by each developer, backed by traceable engineering evidence.
Distinguish measured proficiency, confidence in that measurement, scope of observed work, and last demonstration date.
Compare individual development over time without rewriting prior assessment outcomes or silently mixing methodologies.
Produce role-target gaps, team competency coverage, staffing insights and training priorities that explain their limitations.
Collect a historical baseline once and thereafter process new or invalidated evidence incrementally, with targeted manual refresh.
Operate in constrained on-premises environments without transferring source code to external AI services.
#Heading3 1.4 Product principles [C]
Evidence before scores: no numeric rating when required evidence is insufficient or validation fails.
Engineering substance over volume: source quality, technical depth and attributable engineering activities matter more than commits or lines changed.
Explainability: show source references, reasoning basis, rule/model version, sufficiency and ECI breakdown.
Fair attribution: separate implementation, debugging, testing, review, optimization and security work; no automatic shared credit.
Immutable history: finalized assessment snapshots must never be recomputed or overwritten by later model/rule changes.
Separate advisory and optional human ratings: self/human ratings may be absent; optional official rating uses human approval.
Recoverable, efficient analysis: global deduplication, durable checkpoints, incremental retrieval and resource-aware scheduling.
Governed visibility: authorized managers can view assessments; sensitive operations and exports have distinct permissions.
#Heading2 2. Product scope and boundaries
#Heading3 2.1 In scope [C]
On-premises GitLab discovery, evidence retrieval, stable developer-identity reconciliation and multi-repository aggregation.
SonarQube integration and attribution-aware use of code quality, tests and security evidence where supported.
Versioned standardized skills taxonomy; technology-specific competency indicators; controlled Excel imports and exports; SME-approved emerging skills.
Flexible assessments of one/multiple developers × one/multiple projects/repositories, teams, and organization-wide selections.
Fixed/dynamic reusable scope profiles with versioned definitions and immutable resolved run memberships.
Initial configurable historical baseline and best-effort scheduled and targeted on-demand delta analysis.
Deterministic + extensive AI-assisted source analysis; Qwen3.8 primary with global maximum two calls and CPU-only benchmark-selected fallback.
Strong validation, evidence sufficiency, proficiency scoring, ECI and independent recency treatment.
Historical progression, methodology changes, selective backfill, controlled provisional publication, confidence-aware staffing.
Angular management application, Spring Boot REST APIs, Oracle 19c, SSE progress with REST polling/replay, RBAC, audits and Excel/PDF reports.
Windows Core i5/16 GB RAM, x86 Linux and OpenShift CPU-only compatibility.
#Heading3 2.2 Explicit exclusions / limits [C]
Automatic inference that frequent GitLab contributors are more proficient.
Source-code authorship attribution based only on AI-detected writing style.
Mandatory developer-facing dashboard or mandatory self-assessment.
Mandatory per-result SME verification of production advisory scores.
Retrospective recalculation or alteration of finalized historical snapshots.
Permanent repository cloning/storage in Oracle; temporary controlled source caches remain allowable.
Guarantee that every midnight schedule runs; a missed best-effort execution is allowed.
Assumed permission to export raw code: exports exclude it by default.
Automatic official rating based solely on AI output; optional official ratings require human approval.
Development implementation, SQL DDL or deployment scaffolding before separate explicit authorization.
#Heading3 2.3 Target scale and environment [C]
| Dimension | Requirement
| Developers | 51–250
| GitLab repositories | 101–500
| Primary data platform | Oracle 19c on separately available server
| User-facing runtime | Angular + Java 21/Spring Boot
| Desktop | Windows with Core i5 CPU and 16 GB RAM, no GPU required
| Other deployment targets | x86 Linux and OpenShift CPU-only containers
| Primary AI | Existing internal Qwen3.8 API, reportedly 235K context; verified contract pending
| Primary AI concurrency | Maximum two concurrent requests globally across instances
| Fallback AI | Benchmark-selected compact quantized local model, CPU only
| Scheduling | Configurable; default time NOT fixed or approved
| Persistence | Indefinite persistent assessment, evidence and operational records, subject to overriding mandatory law/policy
#Heading2 3. Stakeholders, roles and access
| Persona | Objective | Required capabilities | Constraints
| Engineering management [C] | Review organizational skills and gaps | View all assessments, progression, coverage, staffing and reports | Management-only app; export rights separately controlled
| Assessment operator [P] | Execute analysis | Run, pause, resume, cancel, retry, reprioritize selected jobs | Permission-granted actions only; auditable
| Skills methodology administrator [P] | Maintain assessment logic | Configure dimensions, rules, ECI caps, taxonomy and methodology versions | Versioned sampled-validation and approval workflow
| Source integration administrator [P] | Maintain connectors | Manage GitLab/Sonar endpoints and service identities | Credentials protected; no exposure to routine viewers
| Reviewer/SME [C] | Validate methodology in pilot; approve emerging skills | Sample findings, inspect evidence, approve taxonomy candidates | No mandatory per-result production SME review
| Optional official-rating approver [C] | Approve formal ratings if used | Controlled review and approval workflow | Distinct from automated advisory ratings
| Developer [C] | Person assessed | No required application access | Assessment visibility limited to management
| Auditor/security administrator [P] | Check sensitive activity | Review access, changes, exports and job-control audit | Least privilege; tamper-resistant records recommended
Access rule [C]: every authorized management viewer can view all developer assessment data; modification, execution, export, integration and approval rights are independent.
#Heading2 4. User journeys and product workflows
#Heading3 4.1 Initial onboarding and baseline
Authorized administrator configures GitLab/SonarQube endpoints, low-privilege integration identities and source coverage.
Import or maintain canonical developer identities, teams, target roles, repository links and skill taxonomy.
Create an assessment profile or ad hoc scope: developers × repositories, inclusion/exclusion rules, history window, targeted competencies and methodology version.
Freeze resolved memberships and source cutoff in a new assessment run; run historical source synchronization.
Analyze attributable technical work, validate findings, map to competencies, evaluate sufficiency, calculate advisory proficiency and ECI.
Publish completed validated competency findings provisionally; mark overall run incomplete until required gates complete.
Produce an original immutable finalized snapshot when the applicable completion criteria are met; optional human ratings remain independent.
#Heading3 4.2 Routine scheduled incremental processing
At configurable frequency, if the application scheduler is available, start a delta collection run.
Query source changes since per-source successful synchronization checkpoints, including updates to older artifacts.
Reuse validated compatible evidence and in-flight shared tasks; analyze changed/invalidated evidence only.
Selectively update affected current advisory competency states and explanations; do not rewrite historical snapshots.
If scheduled execution is missed, do not force immediate catch-up; next execution includes all outstanding changes.
#Heading3 4.3 Manual targeted assessment
Authorized operator selects one/multiple developers and one/multiple repositories (or a saved profile).
System resolves scope and evaluates missing/changed/invalidated evidence.
Shared analysis registry prevents redundant in-flight or completed work; targeted run has independent lifecycle.
Operator tracks live state through SSE with REST polling/replay fallback.
Result clearly labels source coverage, provisional status, ECI and methodology version.
#Heading3 4.4 Evidence drill-down and competency progression
Management opens developer or team skill profile.
UI shows proficiency, ECI, evidence sufficiency, last demonstrated activity, role target and scope.
A selected progression change reveals before/after results, underlying GitLab/SonarQube evidence, change reason (new work/backfill/methodology change/source correction), and model/rule versions.
When confidence is low, staffing insights recommend verification for high-impact assignments without erasing demonstrated proficiency.
#Heading3 4.5 Methodology adjustment
Authorized administrator drafts a new taxonomy/scoring/ECI/model configuration version.
Pilot/sample validation inspects score, explanation, attribution and technical evidence; approval recorded.
Activate version prospectively; reuse independent validated observations and selectively reaggregate affected current advisory states; invoke AI only where evidence incompatible.
Prior immutable snapshots are unchanged; UI flags comparisons across methodologies.
#Heading3 4.6 Export management intelligence
Authorized viewer constructs filtered report configuration (scope, competency, columns, period, masking).
Export permission is checked independently of view permission.
Generated Excel/PDF includes assessment/methodology/source scope metadata, advisory/provisional/insufficient status and evidence references.
Raw source code excluded by default; export action and outcome permanently audited.
#Heading2 5. Detailed product requirements — functional register
Notation: IDs are permanent product requirement identifiers. All entries below reflect confirmed functional intent [C], except where details explicitly say [P]. Priority: M mandatory for agreed core solution, S should-have implementation feature as configured, G governance feature. Acceptance cases reference §13.
| ID | Priority | Requirement | Acceptance evidence
| PR-F001 | M | Register and validate on-prem GitLab and SonarQube connections using least-privilege identities | Integration connection tests and source identity
| PR-F002 | M | Reconcile developer identities via stable GitLab accounts, verified aliases and cross-project contributions | Same developer contributions merge; ambiguous mappings flagged
| PR-F003 | M | Select groups, projects, repos, exclusions and historical periods | Run stores exact frozen scope
| PR-F004 | M | Maintain a standardized technology and detailed competency hierarchy | Browse and edit approved taxonomy versions
| PR-F005 | M | Import/export the taxonomy via Excel; control malformed/conflicting rows | Row-level validation feedback, approved data unchanged on failure
| PR-F006 | G | Propose emergent technologies/competencies through rules/AI; require SME approval | Candidate cannot score as approved skill before approval
| PR-F007 | M | Select developers × repositories for individual, team, project or organization assessments | Scope matrix combinations run correctly
| PR-F008 | M | Save fixed/dynamic reusable profiles and version them | Version and resolved scope immutable for each run
| PR-F009 | M | Configure initial baseline as 6/12/24 months, custom range or all history | Only in-scope history initially considered
| PR-F010 | M | Collect commits, MRs, reviews, pipelines, tests, quality and security evidence as supported | Source-specific coverage/limitations shown; Sonar per-developer/MR capabilities not assumed
| PR-F011 | M | Capture source revisions, event/update times, source IDs and meaningful attribution | Verified evidence can be traced back
| PR-F012 | M | Run best-effort scheduled incremental synchronization | Missed run harmless; next run includes accumulated deltas
| PR-F013 | M | Run targeted on-demand delta for selected developers and repositories | Only missing/changed/invalidated work processed
| PR-F014 | M | Deduplicate compatible in-flight and completed analysis tasks globally | Two overlapping runs share equivalent tasks
| PR-F015 | M | Support advanced control: start/pause/resume/cancel/retry/reprioritize | Actions permissioned, safe and audited
| PR-F016 | M | Resume interrupted hierarchical tasks from Oracle checkpoints | Completed validated work not unnecessarily repeated
| PR-F017 | M | Use extensive AI-assisted source analysis with deterministic technical validation | Evidence-grounded technical observations
| PR-F018 | M | Enforce primary Qwen concurrency ≤2 globally, timeouts, backoff, circuit breaker | Limit and degraded behavior test
| PR-F019 | M | Execute eligible fallback tasks on local CPU model | Fallback model output still validated; proposed triage-only restriction under CR-02, pending approval
| PR-F020 | M | Selectively verify low-confidence/complex fallback findings with Qwen on recovery | Both provenances retained if semantic fallback remains authorized; CR-02 proposes restricting fallback to triage
| PR-F021 | M | Attribute implementation, debugging, testing, reviews, performance and security work distinctly | No unearned identical credit
| PR-F022 | M | Exclude identifiable generated/vendor/boilerplate and credit demonstrable AI-assisted engineering | Attribution policy examples validated
| PR-F023 | M | Reject unsupported model findings via schema/taxonomy, source-reference and attribution checks | Fabricated references quarantined; CR-03 additionally proposes semantic claim validators
| PR-F024 | M | Compute technology-specific proficiency 0–10 using governed dimensions/weights | Result links to methodology and evidence
| PR-F025 | M | Apply multidimensional sufficiency gates before rating | Insufficient evidence yields no numeric score
| PR-F026 | M | Calculate independent ECI 0–100 with technology-specific weights, caps and breakdown | Explanation of ECI components and constraints
| PR-F027 | M | Keep proficiency constant under mere passage of time; show evidence recency and ECI | Aging does not automatically subtract proficiency
| PR-F028 | M | Backfill late historical evidence and reaggregate affected current advisory competencies | Backfill labeled; original snapshot unchanged
| PR-F029 | M | Publish validated partial advisory findings with explicit provisional status | Incomplete run not represented as complete
| PR-F030 | M | Maintain immutable original snapshots, with source/method/model/evidence lineage | Reassessment never overwrites old snapshot
| PR-F031 | M | Compare progression across snapshots and explain reasons and methodology changes | Drill into actual source evidence
| PR-F032 | M | Maintain independent optional self/human ratings and optional human-approved official ratings | Advisory available even without human inputs
| PR-F033 | M | Administer role-based proficiency targets and compare gaps | Developer/team gap views
| PR-F034 | M | Provide comprehensive management dashboards, matrices, team heatmaps, staffing and training insights | Functional filters and summaries
| PR-F035 | M | Flag low-current-confidence competencies in staffing suggestions | Verification suggested for high-impact assignments
| PR-F036 | M | Deliver assessment progress via SSE with REST polling fallback and persisted event replay | Reconnect does not lose state
| PR-F037 | G | Enforce management-only authentication, granular RBAC and protected configuration | Unauthorized action denied server-side
| PR-F038 | G | Audit access-sensitive operations, exports, approvals and job controls indefinitely | Auditable actor/time/action/outcome
| PR-F039 | M | Export governed Excel/PDF with fields, masking, methodology and status labels | Report audited; raw code excluded by default
| PR-F040 | M | Support representative project pilot and sample review of scores, explanations and attribution | Pilot issues/action log before production
| PR-F041 | G | Version methodology and activate only after sampled validation and recorded approval | Only approved version becomes active
| PR-F042 | M | Reuse compatible evidence when methodology changes, selectively reevaluate incompatible work | No mixed-method unexplained current aggregate
| PR-F043 | M | Retain persistent derived assessment and operational records indefinitely | No age-based purge process under Q70 until a formally approved CR-10 retention amendment
| PR-F044 | M | Throttle resource-intensive tasks adaptively across CPU/RAM/API health | Management UI remains responsive
| PR-F045 | M | Support Windows desktop, x86 Linux and OpenShift CPU-only deployment modes | Functional smoke test on each selected target
| PR-F046 | M | Track confidence in source coverage and communicate inaccessible or unavailable source data | No falsely complete coverage claim
| PR-F047 | G | Preserve explicit scope labels: project-limited ≠ organization-wide | No overgeneralized proficiency display
| PR-F048 | G | Restrict score/model/taxonomy/role changes to authorized versions and roles | Change audit and permission checks
| PR-F049 | M | Distinguish technical validity, publication state and optional official rating state | All states independently visible
| PR-F050 | M | Support management filtering by technology, competency, developer, project, team, period and ECI | Functional query and reporting behavior
#Heading2 6. User interface product requirements
| Screen ID | Primary screen | Mandatory user actions / information
| UI-01 | Sign-in & session | Application-managed credentials; login/logout; denied/expired feedback
| UI-02 | Management overview | Total scope, processing status, gaps, confidence, coverage and trends
| UI-03 | Developer directory | Developer search/filter; team, roles, GitLab identity mapping status
| UI-04 | Developer skill profile | Technology proficiency, detailed competencies, ECI, recency, targets and scope
| UI-05 | Evidence explorer | Evidence provenance, source links, actual observations, contributor attribution, validation
| UI-06 | Progression comparison | Historical snapshots, before/after, methodology boundaries and change reason
| UI-07 | Team & project intelligence | Competency heatmaps, role gaps, coverage, project/team comparisons
| UI-08 | Staffing/training insights | Explainable matches, confidence qualifiers, training priorities
| UI-09 | Assessment launch | Fixed/dynamic profiles, scope selectors, date range, expected work
| UI-10 | Job operations | Queue, SSE progress, task status, pause/resume/cancel/retry/prioritize
| UI-11 | Source administration | GitLab/SonarQube endpoints, connectivity checks, inclusions/exclusions
| UI-12 | Skills & role target administration | Controlled taxonomy, Excel import, SME candidate approval, target proficiencies
| UI-13 | Methodology studio | Technology criteria, rule parameters, ECI caps, versions, pilot approval
| UI-14 | AI/resource administration | Primary/fallback config, API health, concurrency, resource settings
| UI-15 | Reports and exports | Dashboard exports, selected fields, masking, methodology metadata
| UI-16 | Users/roles/audit | RBAC users/roles, sessions, sensitive actions, export logs
| UI-17 | Pilot validation workspace | Sample technical findings, review outcomes, deviations and corrections
[P] Layout, exact navigation, visualizations, filter defaults and interaction copy are to be designed; no screen mockup has been approved.
#Heading2 7. Data, identities and product semantics
#Heading3 7.1 Canonical entities [C/P]
An assessment must model developers, verified GitLab identities, teams, projects/repositories, scope profiles and versions, technology/competency taxonomy, roles and role targets, source objects/revisions, source-derived evidence, contributor attribution, AI task outputs, validated observations, rule versions, scoring contributions, ECI breakdowns, advisory current state, immutable assessment snapshots, optional independent human ratings, audits and reports.
#Heading3 7.2 Proficiency and confidence semantics [C]
Proficiency: nullable 0–10 numeric value representing demonstrated technical capability under specific scope and methodology.
ECI: 0–100 independent evidence confidence, with dimension breakdown, deterministic caps and reason codes.
Insufficient evidence: result status without a proficiency number; not equivalent to 0/10.
Recency: last demonstrable relevant work and corroboration currency; may affect ECI but cannot alone reduce historic proficiency.
Advisory vs official: automated output is advisory; optional official rating stored and human-approved separately.
Scope: every result identifies the developer/repository inclusion set and historical evidence period.
History: finalized assessment snapshots are immutable; current advisory state can be replaced by later evidence/methodology projections.
#Heading3 7.3 Important edge cases [C/P]
A reviewer contributes only code review, not source implementation: award review-specific credit, not implementation credit.
A large generated file enters the repository: exclude boilerplate and verify contributions before assessment.
A repository added late exposes older work: mark backfill rather than falsely report new skill acquisition.
A scheduled run is missed: next execution must retrieve outstanding source delta.
Primary AI fails: retries/circuit break, fallback if eligible, preserve checkpoints; unresolved findings not scored.
Model creates invented file reference: quarantine and do not award competence.
Old but valid deep technical work: preserve demonstrated proficiency and express reduced currency through ECI.
One highly substantial and corroborated contribution: may be sufficient if technology criteria permit.
Source history rewritten or force-pushed: prior source revision is superseded and affected current advisory state reevaluated.
Methodology changes: compare historical results with explicit method markers; no retrospective rewriting.
#Heading2 8. Product-level nonfunctional requirements
| ID | Category | Mandatory outcome | Parameter status
| PR-N001 | Security | On-prem source-code processing; least-privilege service identities and management-only access | [C]
| PR-N002 | Isolation | No transmission of source material to external hosted AI services | [C]
| PR-N003 | Responsiveness | Management screens remain operable during resource-intensive processing | [C]; UI latency target [O]
| PR-N004 | Durability | Persist hierarchical checkpoints and task/assessment state in Oracle | [C]
| PR-N005 | Reliability | Bounded retry, circuit breaker, CPU fallback and selective primary reassessment | [C]; exact thresholds [O]
| PR-N006 | Concurrency | Primary AI max two concurrent requests globally | [C]
| PR-N007 | Portability | Windows 16 GB/Core i5, x86 Linux and CPU-only OpenShift | [C]
| PR-N008 | Scale | Handle 51–250 developers and 101–500 repositories | [C]; performance SLO [O]
| PR-N009 | Observability | Monitor API health, inference, task recovery, resource usage, evidence quality and progress | [C]; alerts [O]
| PR-N010 | Records | Persistent derived assessment and operational history indefinite, subject to mandatory policy | [C]
| PR-N011 | Privacy | Governed exports, optional masking, no raw code in exports by default | [C]
| PR-N012 | Audit | Record decisions, versions, actor and sensitive actions | [C]; audit schema [O]
| PR-N013 | Synchronization | Missed schedules do not omit intervening evidence | [C]
| PR-N014 | Traceability | Each scoring/ECI change navigable to technical evidence and method/model versions | [C]
| PR-N015 | Data correctness | No unvalidated source-backed finding used for score | [C]
#Heading2 9. Analytics and reporting product specification
#Heading3 9.1 Developer reports [C]
Developer technology/competency matrix; proficiency and ECI; technical depth, breadth, experience, evidence sufficiency and recency; assigned roles/targets; last two or more historical snapshots; source evidence drill-down; method comparison warnings; optional independent human ratings.
#Heading3 9.2 Team and project intelligence [C]
Technology coverage heatmaps, essential skill gaps, confidence distribution, team aggregates with evidence coverage, developer progression, role target attainment, training priorities, staffing matches with confidence qualification, comparison across assessment periods with scope difference labels.
#Heading3 9.3 Export contract [C]
Excel/PDF, configurable permitted fields, optional masking, authenticated export permission, metadata labeling (scope, period, model/methodology version and advisory/provisional/official status), raw code excluded by default, request and outcome permanently auditable.
#Heading3 9.4 Reporting interpretation safeguards [C/P]
Distinguish missing score and zero proficiency.
Show whether a result is project-restricted or organization-wide.
Show method changes and newly discovered historical evidence as distinct reasons for change.
Avoid presenting scores across heterogeneous methodology versions as directly comparable without warning.
[P] Avoid leaderboards by raw commit count or unexplained composite employee ranking.
#Heading2 10. Lifecycle, states and policy decisions
#Heading3 10.1 Assessment run states [P]
Draft → Queued → Collecting → Analyzing → Validating → Aggregating → Provisional → Completed, with pausing, canceling, failure/retry and superseding branches. Physical states and transition constraints to be formalized in the detailed design.
#Heading3 10.2 Review/publication [C]
Validated per-competency advisory results may be displayed before overall run completion, with a visible provisional indicator. The criteria for a fully completed assessment remain an open configuration design; no incomplete run may masquerade as complete. No routine production SME technical review is required. Optional formal official approval remains a separate workflow.
#Heading3 10.3 Methodology versioning [C]
Change to model prompt, scoring/ECI logic, weighting or taxonomy must carry appropriate versions, sampled validation and approval for material changes, prospective activation, selective reaggregation and explicit comparability warnings. Original historical snapshots remain untouched.
#Heading2 11. Prioritization and release slices — proposed, not yet approved
| Slice | User-visible outcome | Dependencies
| S0 — Foundational governance | Log in, admin sources/users, manage taxonomy and profiles | Oracle, RBAC, configuration
| S1 — Evidence baseline | Run assessment on selected developer/repository scope; see evidence and job state | GitLab/Sonar, sync, source references
| S2 — AI technical intelligence | Validated technical observations, attribution, insufficiency and advisory scores/ECI | Qwen adapter, rule engine, pilot
| S3 — Incremental efficiency | Best-effort deltas, on-demand refresh, deduplication, recovery and resource control | Durable queues, fingerprints
| S4 — Management intelligence | Progression, role gaps, confidence-aware staffing, governed exports | Snapshot lineage, reporting
| S5 — Portability and readiness | Windows/OpenShift packaging, sampled pilot, functional acceptance | All critical features
These slices guide implementation planning but are not a commitment to timeline, staffing or production dates.
#Heading2 12. External dependencies and assumptions register
| ID | Requirement / unknown | Status | Implication
| DEP-01 | Actual Qwen3.8 model ID, API request/response contract, authentication and true context window | [V] | AI adapter, timeout handling and prompt packaging
| DEP-02 | GitLab version/edition, permissions, rate-limit behavior and identity alias reliability | [V] | Source completeness and delta design
| DEP-03 | SonarQube installed version, edition and enabled REST endpoints | [V] | Issue and test/coverage attribution completeness
| DEP-04 | Candidate CPU fallback models and quantization on 16 GB Windows | [O] | Quality and resource limits
| DEP-05 | Scoring indicators/weights and sufficiency thresholds per technology | [O] | Methodology validation; numeric calculation
| DEP-06 | ECI weights, validation caps and calibration | [O] | Defensible confidence semantics
| DEP-07 | Oracle physical schema, indexes, privileges, storage capacity and backup method | [O] | DB implementation plan
| DEP-08 | Policy-compliant indefinite retention and any mandatory deletion exceptions | [V] | Employee information governance
| DEP-09 | Complete approval authority, pilot sample and functional acceptance owner | [O] | Release decisions
| DEP-10 | Hardware budgets and UI/API latency/resource targets | [O] | Benchmark and performance acceptance
| DEP-11 | TLS/proxy, credential store and permitted Qwen plaintext HTTP path | [O] | Confidentiality and security deployment
| DEP-12 | Report masking/permission matrix and persistent export artifacts policy | [O] | Data disclosure controls
No open item above may be represented as technically verified or approved merely because a draft design proposes a default.
#Heading2 13. Product acceptance and testability
The agreed production criterion is functional acceptance of core capabilities, with a representative project pilot and sampled review of scores, evidence explanations and attribution. Detailed quality/performance thresholds are not yet approved.
| Test ID | Product-level scenario | Pass condition
| AT-01 | New developer integrated across multiple repos | One canonical developer profile with evidence provenance
| AT-02 | Fixed and dynamic saved profile | Profile version preserved; resolved members frozen in run
| AT-03 | Initial 12-month baseline | Period-limited source data assessed; traceable snapshot
| AT-04 | Daily execution missed | Next run captures all accumulated source changes
| AT-05 | On-demand individual refresh | Only relevant missing/changed/invalidated evidence analyzed
| AT-06 | Concurrent project and developer assessments | Shared evidence/task dedupe; independent statuses
| AT-07 | Qwen API outage | Bounded retry/circuit breaker; eligible CPU fallback; checkpoint preserved
| AT-08 | Fabricated source citation | Finding rejected/quarantined; cannot affect numeric score
| AT-09 | Insufficient evidence | No numeric score displayed; reason and coverage visible
| AT-10 | Substantial single contribution | Can qualify with defensible corroboration if governed rule permits
| AT-11 | Aging evidence | Proficiency unchanged by mere time; ECI/recency separate
| AT-12 | Historical backfill | Current affected skills refresh; original snapshot preserved; change labeled
| AT-13 | Methodology update | Selected current reaggregation; historical snapshots unchanged
| AT-14 | Optional human ratings absent | Automated advisory scoring and dashboards still work
| AT-15 | Provisional publication | Only validated results shown; overall assessment marked incomplete
| AT-16 | SSE interrupted | REST/replay retrieves status; backend processing continues
| AT-17 | Restricted role attempts export | Export denied and audited
| AT-18 | Authorized Excel/PDF report | Metadata, status labels and permitted fields included; raw code absent
| AT-19 | Resource pressure on Windows | Adaptive throttle protects responsive management operations
| AT-20 | Pilot sampled review | Reviewer can inspect sample ratings, explanation and contributor attribution
| AT-21 | Historical records beyond configured age | No system-driven routine purge of persistent records
| AT-22 | High-impact staffing selection with stale skill evidence | Recommendation retains proficiency but highlights confidence limitation
#Heading2 14. Discovery decision traceability Q1–Q75
The crosswalk maps clusters of decisions to the product requirements. Full individual question-by-question wording is retained in the earlier engineering baseline document; this section summarizes functional outcomes without adding approvals.
| Questions | Approved product decision family | Product sections
| Q1–Q10 | GitLab, taxonomy, detailed skills, evidence, Sonar, independent human and AI ratings | §§1, 4–7
| Q11–Q20 | Deployment, scale, cadence, snapshots, governance, role targets | §§2, 3, 8–10
| Q21–Q30 | Progression evidence, detailed scoring, source retention, Oracle and access | §§5, 7–9
| Q31–Q40 | Skill discovery, source code analysis, attribution, Qwen/fallback, checkpoints, adaptive execution | §§4–8
| Q41–Q50 | Observability, CPU fallback choice, strict validation, ECI, reports, UI, SSE, job controls, provisional publication | §§4–10
| Q51–Q60 | Profiles, incremental deltas, best-effort scheduling, baseline windows, backfill, recency, staffing, optional verification and pilot | §§4–10, 13
| Q61–Q70 | Sample-based pilot, methodology governance, selective reaggregation, scoring, sufficiency, ECI, CPU model benchmarking, Qwen resilience and retention | §§4–13
| Q71–Q75 | RBAC/security, adaptive resource control, exports, functional acceptance and final document scope | §§3, 8, 9, 13
#Heading2 15. Definition of ready for implementation planning
The PRD is ready for review when stakeholders can trace each product capability to a source decision, an intended user journey, measurable acceptance scenario and recorded unresolved parameter. Detailed implementation planning should then use the companion Detailed Requirements & Design Document to establish API contracts, data entities, algorithms, screens, deployment packages and a dependency-ordered backlog.
Approval requested: Confirm the PRD as the product baseline, or provide document-specific corrections. This is separate from architecture/design approval and separate again from authorization to generate executable code, database DDL or scaffolding.
End of PRD v1.0 — Draft for review. Development authorization: NOT GRANTED.
#Heading2 16. Design-review incorporation register (CR-01–CR-12)
Status legend: [C] Q1–Q75 confirmed and retained; [R2] recommended v2 change awaiting product/architecture authorization; [V] requires environment verification; [O] unresolved value or policy. The reviewer’s findings are not treated as automatically approved changes. Where an [R2] recommendation conflicts with a [C] decision, the previous decision remains binding until a formal resolution is approved.
| Change | Review issue | v2 requirement response | Approval state | Principal original requirement links
| CR-01 | Excessive inference workload | MR/change-set-centric scheduling, deterministic gating, benchmark throughput before build | [R2] | PR-F009, F010, F014, F017, F018, F044
| CR-02 | Small local model unreliable for deep semantic skill claims | Restrict CPU fallback to triage by default; qualification gate before competency claims | [R2], conflicts with unrestricted fallback interpretation | PR-F019, F020
| CR-03 | Schema/reference validation does not prove correctness | Typed technical claim validators, adjudicated calibration set, measurable precision and attribution | [R2] | PR-F017, F023, F024, F040
| CR-04 | Squash/rebase/cherry-pick and missing authors | Hybrid GitLab API + temporary Git object retrieval, confidence-aware attribution | [R2] | PR-F002, F010, F011, F021
| CR-05 | SonarQube version/edition restrictions | Capability discovery, no assumption of individual coverage or MR-linked issue authorship | [R2]/[V] | PR-F001, F010, F021
| CR-06 | Proficiency scale undefined; AI authorship cannot be inferred | Anchor level descriptors and technology-specific indicators; narrow generated-code policy | [R2] | PR-F022, F024, F033
| CR-07 | Scoring triggers unwanted re-inference; taxonomy remapping expensive | Five-layer observation/competency/scoring split, separate version and fingerprints | [R2] | PR-F014, F017, F024, F041, F042
| CR-08 | Ambiguous current profile and indefinite provisional runs | Canonical organization-wide view plus scoped views; explicit run completion/coverage statuses | [R2] | PR-F029, F030, F031, F047, F049
| CR-09 | Shared desktop/container queue, unknown model ID, plaintext transport | One active deployment domain per Oracle schema; secure Qwen transport; verify model identity | [R2]/[V] | PR-F018, F045
| CR-10 | Indefinite operations data and employee privacy | Retention tiering and legal/HR review; preserve Q70 until approval | [R2], conflicts with Q70 | PR-F038, F043
| CR-11 | Bias against non-code roles and employee challenge | Coverage/role applicability, evidence limitations and manager-mediated correction channel | [R2] | PR-F021, F032, F034, F035, F046
| CR-12 | Scope too broad for initial delivery | Phased rollout with minimum viable vertical slice while preserving complete final product scope | [R2] | PR-F001–F050, PR-N001–N015
#Heading3 16.1 Baseline preservation and change authority
The final product scope is not reduced by planning a smaller first release. Requirements for fixed/dynamic profiles, SSE replay, advanced job controls, CPU fallback, multiple deployment modes, optional human ratings and emerging-skill discovery remain in the target scope unless individually amended.
The initial Q74 selection is functional acceptance. Proposed calibration thresholds and deeper tests are design recommendations and must not silently become new binding release gates.
The initial Q70 decision is indefinite retention of persistent assessment and operational records, subject to mandatory law or organization policy. Proposed operational compaction is explicitly a change request, not an already-approved exception.
Q37–Q40 and Q68–Q69 confirmed primary Qwen plus benchmark-selected CPU fallback and selective primary re-evaluation. Constraining fallback to triage is an unresolved proposed revision.
The reported primary AI name/context are environment-reported claims rather than verified model metadata. No prompt budget may assume a 235K context window until verified.
#Heading2 17. Detailed product semantics: defensible proficiency and evidence
#Heading3 17.1 Proposed standardized rating anchors [R2]
| Rating | Proposed descriptor | Minimum interpretation (must be adapted for each competency)
| 0 | No demonstrated capability despite adequate applicable evidence | Only where sufficient opportunity/coverage has been established; not a proxy for missing work
| 1 | Introductory | Minimal verified practical execution in narrowly bounded tasks
| 2 | Basic | Elementary implementation with limited autonomy and complexity
| 3 | Foundational | Basic functioning implementations using established patterns
| 4 | Developing | Moderately complex implementation with partial engineering judgment
| 5 | Independent practitioner | Independently delivers normal work with meaningful tests and quality
| 6 | Proficient | Consistently produces production-quality implementations and handles common failure cases
| 7 | Highly proficient | Handles difficult failure modes, sophisticated patterns and complex features
| 8 | Advanced | Demonstrates substantial architecture, scalability, security or resilience expertise
| 9 | Technical leader in domain | Independently resolves systemic problems and establishes reusable technical approaches
| 10 | Exceptional domain authority | Repeatedly demonstrates exceptional technical depth, innovation and broad engineering impact
Not a numeric rating: INSUFFICIENT_EVIDENCE, NOT_APPLICABLE, NOT_EVALUATED, PROVISIONAL_UNVERIFIED; these must never be coerced to zero. Numeric 0 is only permissible where an approved methodology can establish meaningful evidence of lack of demonstrated capability rather than absence of source activity. Neither job title, GitLab volume nor seniority is sufficient evidence of proficiency.
Technology-specific rubric illustrations [R2]: Kafka includes producer/consumer fundamentals, serialization, consumer-group operation, manual/transactional offset processing, deduplication/idempotency, failure recovery, ordering, partition strategy and performance tuning. Spring Boot includes dependency injection, API contracts, validation, transactional correctness, security, observability and production resilience. Angular includes component design, reactive data flows, accessibility, routing, change-detection performance, testing and security. Oracle includes SQL correctness, indexing, execution plans, concurrency, transactions, recoverability and optimization. These indicators shall each have documented observable evidence, applicability, disqualifying counter-evidence, source requirements and competency-specific score anchors before activation.
#Heading3 17.2 Separating scores, confidence and assessment coverage [C/R2]
For every displayed competency: show proficiency /10 (nullable), evidence confidence /100, technical evidence coverage, source-scope completeness, recency, attribution quality, methodology version, rating status and optional separately approved official rating. A manager must be able to distinguish a low score under strong evidence from an uncertain score under limited visibility. Recency alone cannot reduce established historical proficiency; it may affect ECI and decision-support warnings.
#Heading3 17.3 Calibration and accuracy policy [R2]
Before approving a scoring rubric, prepare a labelled, adjudicated corpus stratified by technology, MR complexity, type of contribution and hard negative examples. At least two qualified reviewers should independently review a sample with discrepancies resolved by an SME, and record the reference label, evidence and disagreement. Proposed pilot targets (not yet approved): ≥95% precision for accepted technical claims; ≥98% attributable contributor decisions on adjudicated samples; ≥90% competency mapping accuracy; no fabricated cited reference accepted; ≥85% of rated examples within ±1 point of SME reference. Report recall, class imbalance, uncertainty intervals, sample sizes and false-positive examples. A claim-specific checker can support but cannot mathematically prove arbitrary semantic interpretations; keep a human adjudication sample in the methodology pilot without requiring per-record human approval in production.
#Heading2 18. Product behavior for AI capacity and extensive code analysis
#Heading3 18.1 Real workload and capacity assumptions [R2/V]
The latest user-provided scenario is fewer than 20,000 total historical MRs across more than 100 active developers. This does not establish MRs per day, average diff size, number of AI prompts per eligible MR or historical period coverage. Baseline calculation: duration_seconds ≈ distinct_MRs × AI_eligible_fraction × calls_per_eligible_MR × measured_p95_or_mean_latency / (2 × effective_utilization) with a separately modelled additional fraction for MR/developer roll-up calls, retries and interruptions. 2 is the confirmed global Qwen concurrency, not a guarantee of two continuously available dedicated slots.
| Illustrative scenario, 20,000 MRs | Eligible fraction | Calls per eligible MR | Mean latency | Effective Qwen utilization | Inference-only elapsed
| Minimal, one prompt for every MR | 100% | 1.0 | 30 s | 70% | ~5.0 days
| Moderate screening | 50% | 1.5 | 30 s | 70% | ~3.7 days
| Strong screening | 25% | 1.5 | 30 s | 70% | ~1.9 days
| Selective screening | 10% | 1.5 | 30 s | 70% | ~0.7 days
These are illustrative Qwen inference times only; collection, source retrieval, static extraction, queue, database aggregation, integration and QA are excluded. A 20,000-MR workload is a cap for this scenario, not a confirmed count of distinct nonduplicated MRs. The original larger-scale product requirement of 51–250 developers/101–500 repositories remains supported by design, with performance verified separately.
#Heading3 18.2 Semantically extensive but selectively invoked [R2]
The default analysis unit should be a merge request or attribution-preserving change set, not a separate expensive inference for each method or commit. Use individual commits/files where needed for identity, source lineage and claim validation. Filter formatting-only modifications, locked dependencies, generated/vendor trees, purely mechanical changes and duplicates before inference. Do not exclude security-critical configuration, documentation with technical design evidence, code reviews or test-only contributions merely because they are small. Very large MRs may be decomposed into coherent subchanges, maintaining their parent MR and contributor lineage. Sampling of old history is a configurable coverage-reducing alternative, never silently equivalent to full-history assessment.
#Heading3 18.3 AI provider and source-code handling [C/R2/V]
Qwen is the selected on-prem primary. A commercial coding agent is not automatically authorized to receive proprietary GitLab source. Using Codex/Claude for the assessment workload is an optional later procurement/security decision; development-agent choice must not silently change the runtime architecture. Production source-code inference traffic should be protected through an approved secure channel. Verify endpoint model ID, tokenizer, effective max input/output sizes, inference throughput, retries, request IDs and rate sharing before claiming P0 feasibility.
#Heading2 19. Fairness, corrections and product guardrails [R2]
Display a persistent label: “Evidence-based engineering advisory; does not measure all dimensions of professional performance.”
Separate role applicability from evidence absence. Architects, team leads, reviewers, incident responders, new joiners, pair programmers and engineers working outside integrated repos may have limited observable code evidence.
Show source inclusion, exclusions, coverage, uncertain identity and AI/model limitations beside staffing or skills rankings; do not rank insufficient-evidence cases as lowest proficiency.
Preserve management-only application access [C]. A proposed manager/HR-mediated correction workflow may allow evidence correction or identity disputes without adding a developer dashboard.
Maintain original published assessment immutable; accepted correction generates linked replacement/current projection and a new audit record. Scope or attribution corrections require traceable reason and authorized actor.
Recommend prohibiting fully automated adverse employment decisions based solely on advisory scores. Any HR use requires a separately approved policy and review.
PR-F022 must not attempt undisclosed classification of AI-written code from style; credit is for attributable engineering contributions, while clearly identifiable vendor/boilerplate/generated artifacts are excluded.
#Heading2 20. Canonical organization-wide profile and snapshot completion [R2]
Canonical current view: one explicitly configured organization-wide source universe and active approved methodology drive each developer’s default current profile. A project/individual/repository-specific assessment is displayed as a scope-limited view and must never silently overwrite the canonical profile. Additional source evidence can update the canonical view only if the source falls within its approved inclusion policy, attribution is verified and relevant aggregation is rerun.
Independent state dimensions: execution (QUEUED, RUNNING, WAITING_EXTERNAL, SUCCEEDED, SUCCEEDED_WITH_LIMITATIONS, FAILED, CANCELLED); publication (UNPUBLISHED, PARTIALLY_PUBLISHED, FINALIZED); evidence result (VERIFIED, PARTIAL, INSUFFICIENT, UNVERIFIABLE); official rating (ABSENT, PENDING, APPROVED, REJECTED). Do not conflate them. Assessment finalization policy must specify mandatory task closure, source watermark, terminal failure treatment, excluded work, maximum pending wait and user-visible outstanding counts. A best-effort run may end SUCCEEDED_WITH_LIMITATIONS, never masquerading as fully covered.
#Heading2 21. Recommended first release and whole-product roadmap [R2]
| Stage | Proposed scope | Verification exit
| P0 feasibility | Representative MRs, real measured model/call latency, Sonar edition, Git retrieval paths, scoring anchors and adjudicated calibration sample | Signed feasibility evidence; stop/go decision
| P1 vertical slice | 2–3 selected technologies; one deployment environment; MR extraction → validated observations → mapping → rating/ECI → UI explanation | End-to-end sample traceability
| P2 incremental intelligence | Delta/backfill; durable checkpoints; canonical current view; snapshots; exception states | Resume/idempotency and invariant tests
| P3 management value | RBAC, dashboards, progression, role targets, audit, governed Excel/PDF | Manager workflow acceptance
| P4 complete approved scope | Advanced job controls, dynamic profiles, SSE replay, emerging skill discovery, CPU fallback, optional official rating and supported additional deployment targets | Full PRD functional acceptance
The release sequence is not permission to remove previously approved requirements. Development remains explicitly not authorized.
#Heading2 22. Supplemental functional requirements and acceptance tests [R2]
| Supplement ID | Requirement / recommended amendment | Objective acceptance evidence
| PR-F051 | Run real measured capacity benchmark on statistically representative historical MRs | Result contains latency distribution, token use, filter rate, retries and projected baseline time
| PR-F052 | Preserve attribution under squash/rebase/cherry-pick, co-author and ambiguous-email scenarios | Distinct positive/negative fixtures; ambiguous contributor never silently credited
| PR-F053 | Support temporary shallow/partial Git retrieval when API diffs truncate | Diff completeness indicator; temporary checkout cleaned
| PR-F054 | Emit typed, taxonomy-neutral observations with source-backed claim validators | Evidence can be remapped without model reinference when semantically sufficient
| PR-F055 | Expose canonical organization-wide current profile separately from scoped run results | Scoped result never overwrites org-wide default
| PR-F056 | Distinguish run completion, publication and evidence coverage | Timeout/partial outcomes remain explicitly labelled
| PR-F057 | Use versioned proficiency level descriptors and competency indicators | SME rubric review and deterministic applicability tests
| PR-F058 | Introduce adjudicated labelled pilot set and precision/attribution measurement | Calibration report with denominators, confidence ranges and error analysis
| PR-F059 | Display observation bias and permissible use warnings, with manager-mediated dispute proposal | Unobservable contributor receives incomplete coverage—not automatically low score
| PR-F060 | Detect Sonar integration capabilities before enabling unsupported attribution measures | Unsupported capability is clearly unavailable without invented score
| PR-F061 | Distinguish source, observation, mapping, score and snapshot version dependencies | Weight-only change causes zero model calls
| PR-F062 | Apply source transport security and log/cache minimization | Secure-channel validation and negative credential/log tests
The original PR-F001–PR-F050 identifiers are unchanged. PR-F051–PR-F062 are proposed additions requiring formal approval, not newly approved discovery responses.
#Heading2 23. Open approval and verification register for implementation planning
| ID | Decision/verification required | Owner role (proposed) | Blocking impact
| V2-O01 | Actual distinct 20k MR distribution, change size, repos and excluded content | GitLab integration owner | Capacity estimates
| V2-O02 | Exact Qwen model ID, API contract, effective context window, tokens/sec and shared capacity | AI infrastructure owner | Chunking, cost and throughput
| V2-O03 | Final 0–10 anchors, role targets, technology indicator map | Tech SMEs/product owner | Defensible scores
| V2-O04 | Labelled pilot set size, adjudication protocol and acceptance thresholds | QA + SMEs | Methodology approval
| V2-O05 | CPU fallback triage-only revision versus approved broader fallback behavior | Architecture authority | Model responsibilities
| V2-O06 | SonarQube edition/version and branch/MR capabilities | Source integration owner | Attribution and quality evidence
| V2-O07 | Canonical evidence universe, profile update policy and scope visibility | Product owner | Manager reporting
| V2-O08 | Run terminalization SLA/deadline, partial publication criteria | Product/operations | Snapshot finalization
| V2-O09 | Data retention revision, HR/legal privacy requirements | HR/legal/security | Data lifecycle
| V2-O10 | Secure Qwen transport method; exception governance if no TLS path | Security/infrastructure | Production transport
| V2-O11 | Primary production environment; separate Oracle-schema execution domains | DevOps/architecture | Deployment topology
| V2-O12 | Pair-programming/coauthor and dispute handling rules | Product/HR/SMEs | Fairness/attribution
| V2-O13 | Default sample/replay policy for all-history with bounded compute | Product/architecture | Evidence completeness
| V2-O14 | Exact plugin, SDK, GitLab/Sonar API contract and access permissions | Integration owner | Source extraction
| V2-O15 | Score method dependencies, confidence caps, sufficiency parameter values | SMEs/architecture | Reproducible scoring
| V2-O16 | Which CR-01–CR-12 are accepted versus deferred | Product/architecture | v2 approval baseline
