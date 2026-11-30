#Heading1 Developer Skills Assessment & Engineering Competency Intelligence System
#Heading2 Detailed Requirements & Design Document (DRD) — Version 2.0 (review draft)
Status: Comprehensive v2 review draft paired with PRD v2.0, incorporating Claude review; Q1–Q75 preserved unless a tracked [R2] change is approved; discovery complete. Development authorization: NOT GRANTED.Updated: 30 November 2026; v1 source dated 20 November 2026Classification: Internal design; no individual developer assessment data included.Design convention: [C] confirmed through discovery; [R] recommended implementation proposal; [V] requires verification; [O] open decision/parameter. A recommendation is not an approved choice.
Companion document: Developer_Skills_Assessment_PRD_v2.0 (PR-F001–PR-F050, PR-N001–PR-N015). Document precedence: confirmed Q1–Q75 decisions → approved PRD → approved detailed design; recommendations and assumptions do not become approved by inclusion. Scope note: Sections 1–22 set out the architecture baseline; sections 23–34 elaborate detailed requirements, conceptual data dictionary, interface behavior, use-case exceptions, security threats, tests and implementation planning inputs.
#Heading2 1. Executive decision record
Mission [C]. Build a management-only, on-premises competency assessment application that extracts attributable engineering evidence from a self-managed GitLab installation and SonarQube, analyzes actual technical work using deterministic rules plus governed AI, and provides detailed technology-level and competency-level ratings (0–10), numerical evidence confidence (0–100), progression, role gaps and staffing intelligence. Automated scoring is advisory. Historical assessments retain their original results and methodology versions; optional human/self-ratings remain independent, and an optional official-rating process is human-approved when used.
Core topology [C]. Angular SPA; Java 21 / Spring Boot REST APIs; Oracle 19c hosted on an accessible server; Qwen3.8 server API with reported ~235K context window, configurable HTTP endpoint and global concurrency of 2; benchmark-selected local CPU-only fallback; direct internal GitLab/SonarQube/Oracle connectivity. Support a Windows Core i5/16 GB workstation, Linux x86 and OpenShift CPU-only runtime. Target 51–250 developers and 101–500 repositories.
Operational model [C]. An initial full baseline of a configurable 6/12/24-month, custom or all-history period; thereafter best-effort configurable periodic deltas and targeted manual delta assessments, with global shared-task deduplication and Oracle-backed checkpoints. If a scheduled execution is missed, wait for the next scheduled execution; it must still collect the accumulated changes. Allow start/pause/resume/cancel/retry/reprioritize and dependency-aware workflows. Progress uses SSE plus REST polling fallback and persisted event replay.
Assessment integrity [C]. Strict source-backed AI validation, reliable contributor attribution, multidimensional evidence sufficiency, insufficient-evidence status rather than unsupported rating, no automatic time-based proficiency decay, separate recency effects on ECI, controlled partial publication of validated advisory findings, and immutable finalized historical snapshots. Historical backfill or new methodology can selectively refresh the current advisory state, but cannot overwrite prior assessment snapshots.
Governance [C]. Application-managed management users; granular RBAC, protected service credentials, sessions and comprehensive security auditing. All authorized management users may view all developer assessments; execution/configuration/approval/export permissions differ. Exports are governed Excel/PDF, with optional masking, methodology/scope metadata and no raw source code by default. Persistent derived assessment and operational records retained indefinitely, subject to overriding mandatory law/policy; temporary code caches are cleaned.
Quality gate [C]. Representative project pilot and sample-based review of ratings, technical explanations and attribution; functional acceptance of core capabilities. No mandatory case-by-case technical review in production. Human ratings are optional; if an official rating is explicitly used, its approval is human-controlled. Scoring-methodology changes use versioning, sampled validation, recorded approval and prospective activation.
Non-goal [C]. Do not infer an employee’s capability solely from commit counts, GitLab activity totals, repository ownership or code styling. Do not claim all historical code was authored by a contributor without independent attribution.
#Heading2 2. Architectural drivers and boundaries
#Heading3 2.1 Functional drivers [C]
Discover technologies and granular technical competencies demonstrated by individual contributors across multiple projects.
Analyze commits, merge requests, reviews, CI/CD, tests, code quality and security evidence where APIs and access permit.
Maintain standardized, SME-governed competency taxonomy with Excel import/export and Oracle master data.
Score implementation, debugging, review, testing, optimization and security contributions independently, without automatic double credit.
Explain scores, evidence sufficiency, ECI, role-target attainment and differences between snapshots through GitLab/SonarQube references.
Offer developer, team, project and organization-level analytics and governed staffing/training insights.
Support reusable, versioned fixed/dynamic assessment profiles, and preserve resolved developer/repository membership for each run.
Preserve evidence and decision lineage over methodology/model changes, without historical recalculation.
#Heading3 2.2 Nonfunctional drivers [C]
On premises only for source-code analysis; no external source-code transmission.
Scale 51–250 developer identities, 101–500 repositories.
Windows Core i5/16 GB RAM when app and local fallback are on same device; Oracle on separate server.
Shared server Qwen3.8 API limited to two simultaneous requests across all instances, not two per worker.
Best-effort scheduling, but durable task recovery, evidence correctness, duplicate processing prevention, and management-responsive UI.
Broad persistent history; no automatic deletion based on elapsed time.
CPU-only/OpenShift-compatible fallback, benchmark-chosen rather than preselected.
#Heading3 2.3 Boundaries
Included [C]: assessment application, integrations, analysis orchestration, score/ECI engine, evidence lineage, management UI, reporting, security and deployment options.Not authorized: executable application code, DDL, repositories, build/deployment scaffolds or production configuration.Not asserted as fact [V]: exact Qwen3.8 model designation or API protocol, SonarQube version and enabled APIs, available host hardware allocations, Oracle partitioning license/edition, GitLab edition/version, API rate-limit behavior, specific thresholds or model performance.
#Heading2 3. Logical solution architecture
#Heading3 3.1 Layered modules [R]
| Layer | Modules | Principal responsibilities
| Presentation | Angular management SPA | Profiles, assessment job control, evidence drill-down, dashboards, governance, export
| Access/API | Spring Boot REST + Spring Security + SSE | Authentication, RBAC, validation, queries, streaming events, export orchestration
| Orchestration | Assessment coordinator, queue, scheduler, resource controller | DAG scheduling, shared tasks, retries, leases, lifecycle, adaptive throttling
| Source integration | GitLab connector, SonarQube connector, identity resolver | Discovery, paginated delta sync, canonical events, association to developers
| Evidence intelligence | Diff parser, deterministic extractor, AI prompt/response adapters, validator | Source-backed observations, specialized contribution attribution, quarantine
| Competency intelligence | Taxonomy/rules registry, sufficiency gate, scorer, ECI engine | Configurable technology-specific assessment with explainable contributions
| Historical intelligence | Snapshot service, comparison, methodology lineage | Immutable snapshots, selective reaggregation, backfill and reason codes
| Persistence | Oracle 19c | Configuration, source metadata, evidence, task graphs, snapshots, audit, events
| Reporting | Analytics projection, Excel/PDF service | Role gaps, heatmaps, progress, comparisons, governed exports
[R] Modular monolith first, not distributed microservices: Spring Boot logically modularized, with optional separate resource-bound analysis worker process. For a 16 GB desktop, deploying multiple mandatory microservices would add resource pressure without a confirmed need. Separate worker processes/pods on OpenShift can reuse the same code/modules and shared Oracle task tables.
#Heading3 3.2 Trust zones [R]
Management zone: browser/Angular, no raw tokens or scoring secrets.
Application zone: Spring Boot API, session/RBAC and approved reports.
Analysis zone: isolated temporary checkout/diff workspace and local CPU fallback; restricted outbound access to configured internal sources only.
Data zone: Oracle; least-privilege app schema, protected secrets and backup access.
External internal systems: GitLab, SonarQube, Qwen3.8 server; service identities scoped to minimum required APIs.
HTTP Qwen transport [C/V]. The existing endpoint is described as HTTP. [R] Use an internal TLS reverse proxy/mTLS or similarly approved transport control, or document a risk exception before shipping sensitive snippets. Avoid exposing raw code or secrets to logs. Do not assume the reported 235K token capacity is usable for every request.
#Heading3 3.3 Windows and OpenShift topology [R]
Windows: Angular static assets served by local Spring Boot or a local lightweight static server; Spring Boot API + assessment worker + quantized fallback runtime installed locally; outbound internal calls to server-hosted Oracle, GitLab, SonarQube and primary Qwen. No desktop Oracle server. Use one local inference worker initially until benchmark confirms capacity. Scheduling is best-effort while running.
OpenShift: Angular static frontend, Spring Boot API, and optional separate resource-limited analysis worker deployments; same Oracle database and primary Qwen endpoint. CPU-only quantized runtime as a worker container/image. Restrict pod permissions, persistent artifacts, egress and management endpoints; define CPU/memory requests/limits after capacity tests. No GPU assumption.
[R] Avoid multiple independent scheduled jobs where two deployment instances use the same Oracle data: lightweight scheduler ownership guard. Global Qwen semaphore remains database-coordinated. Missed scheduler executions need not trigger immediate catch-up, but the next execution must include outstanding source deltas.
#Heading2 4. Functional domain model
#Heading3 4.1 Developer and project entities [R]
Developer identity: stable internal developer ID, GitLab user ID, normalized verified email aliases, active/inactive flag, optional team/role mappings and dates.
Repository/project: GitLab project ID, namespace, default branch, visibility, active/inclusion state, Sonar project mapping and collection capabilities.
Team/role: configured assignments; role-based expected competency/proficiency targets. Historical role/team membership recorded when relevant to assessment scopes.
Technology/competency: controlled taxonomy, version, competency indicators, synonyms and parent-child relationships. Automated discovery adds candidates, not active taxonomy entries without SME approval.
#Heading3 4.2 Scope semantics [C/R]
Filter developers and repositories independently. Allow individual, selected team, selected project(s) and organization scopes.
For dynamic profiles, resolve current membership at execution start, then freeze that resolved list and source cutoff in the run record.
[R] Support assessment scope labels (project-only, repository-set, organization-wide) on every result. A project-limited score must not be represented as enterprise-wide proficiency.
Different scope aggregates may reference the same immutable technical evidence, while maintaining independent run state, score and publication status.
#Heading3 4.3 Score/status semantics [C]
Each current competency result has: developer, competency, scope, date window, methodology version, optional numeric proficiency (0–10), ECI (0–100), evidence sufficiency decision, recency, attribution quality, status, contributing evidence IDs, before/after change explanation, and provenance. Statuses include at minimum: insufficient evidence, provisional validated, current advisory, superseded current advisory, and historically finalized; optional official human rating is recorded separately.
[R] Treat the two status axes independently: technical validity (accepted/quarantined/insufficient) and publication state (draft/provisional/published/superseded), rather than overloading one field.
#Heading2 5. Oracle 19c conceptual data model — no DDL
#Heading3 5.1 Proposed logical groups [R]
| Group | Suggested logical entities | Essential relationships
| Security | USER_ACCOUNT, ROLE, PERMISSION, USER_ROLE, ROLE_PERMISSION, AUTH_SESSION, SECRET_REFERENCE | User-to-role and permission assignments; events reference actor
| Source | GITLAB_INSTANCE, SONAR_INSTANCE, DEVELOPER, DEVELOPER_ALIAS, GITLAB_PROJECT, SONAR_PROJECT_LINK, TEAM, TEAM_MEMBER | GitLab stable IDs, source-to-developer/project mappings
| Taxonomy | TECHNOLOGY, COMPETENCY, COMPETENCY_INDICATOR, TAXONOMY_VERSION, SKILL_CANDIDATE, ROLE_TARGET | Technology-to-competency/indicator hierarchy, versioned target expectations
| Methodology | METHODOLOGY_VERSION, DIMENSION, SCORING_RULE, RULE_PARAMETER, SUFFICIENCY_POLICY, ECI_POLICY, METHOD_APPROVAL, METHOD_DEPENDENCY | Active/pending/retired versions and deterministic dependency links
| Assessment scope | ASSESSMENT_PROFILE, PROFILE_VERSION, PROFILE_SELECTOR, ASSESSMENT_RUN, RUN_SCOPE_DEVELOPER, RUN_SCOPE_PROJECT | Profile versions plus immutable resolved actual membership
| Source events | SOURCE_SYNC_CURSOR, SOURCE_OBJECT, CHANGESET, SOURCE_EVENT, COLLECTION_BATCH, SOURCE_OBJECT_VERSION | Stable source identifiers, modified-object versions and acquisition watermarks
| Evidence | EVIDENCE_OBSERVATION, EVIDENCE_REFERENCE, ATTRIBUTION, EVIDENCE_VALIDATION, QUARANTINED_FINDING, EVIDENCE_FINGERPRINT | Observations point to exact source revisions and validation decisions
| AI execution | ANALYSIS_TASK, TASK_DEPENDENCY, TASK_SUBSCRIBER, TASK_ATTEMPT, MODEL_CONFIG_VERSION, INFERENCE_RECORD, WORKER_LEASE, API_SLOT_LEASE | Shared tasks, DAG dependencies, model attempts, global concurrency
| Scoring | COMPETENCY_CONTRIBUTION, SUFFICIENCY_RESULT, ECI_BREAKDOWN, CURRENT_ADVISORY_STATE, ASSESSMENT_RESULT | Derived contributions, validated current aggregates, historical run results
| Snapshots | ASSESSMENT_SNAPSHOT, SNAPSHOT_RESULT, SCORE_CHANGE_REASON, METHOD_COMPARISON_MARKER, OPTIONAL_HUMAN_RATING | Append-only snapshots and independent optional human records
| Operations | PROGRESS_EVENT, JOB_CONTROL_AUDIT, SECURITY_AUDIT, CONFIG_CHANGE_AUDIT, EXPORT_AUDIT, REPORT_REQUEST | Persistent event replay, governance actions, exports
Names are logical design suggestions, not approved physical table identifiers. Oracle DDL, constraints, sequences/identities, packages and migrations are deliberately omitted.
#Heading3 5.2 Core relationship and integrity rules [R]
ASSESSMENT_RUN refers to exactly one frozen profile version or an explicit ad hoc scope; its resolved scope entries do not mutate after start.
SOURCE_OBJECT_VERSION identifies a stable source object and its content/revision fingerprint; canonical evidence observations link to precise versions.
EVIDENCE_OBSERVATION is immutable after acceptance; corrections append a replacement observation and a supersession relationship.
ANALYSIS_TASK is globally unique by a compatibility fingerprint and may have many subscriber runs. Canceling one subscriber does not cancel a still-needed shared task.
TASK_ATTEMPT captures request and model version, validation result, failure and retry metadata. Do not store raw source or credentials in telemetry.
COMPETENCY_CONTRIBUTION associates technical observations with a methodology version and dimension; incompatible versions must not be silently mixed.
ASSESSMENT_SNAPSHOT and its snapshot results are append-only once finalized, retaining the methodology ID, resolved scope, ECI explanation and references.
CURRENT_ADVISORY_STATE is a replaceable/latest projection, not the historical record; it can change after new evidence, historical backfill or methodology activation.
EXPORT_AUDIT stores requestor, permission result, export filter, assessment/version, format and outcome; define whether generated report binaries are retained as an open design detail.
Persistent assessment/operational records do not expire automatically [C]. Temporary source workspaces can be purged [C].
#Heading3 5.3 Indexing and capacity [R/V]
Candidate unique keys: external (instance_id, project_id); (instance_id, gitlab_user_id); (source_object_id, revision); (analysis_type, content_fingerprint, model_version, rule_version, prompt_version); (run_id, developer_id, competency_id, methodology_version).
Candidate access indexes: developer/competency/time, repository/source-update, job-state/priority/lease expiry, evidence references, methodology activation date, audit actor/time, report snapshot/time.
[R] Evaluate partitioning large event, attempt, and audit tables by time after actual growth measurement; Oracle partitioning availability/licensing must be confirmed [V], not assumed.
[R] Use bounded JSON/CLOB storage for structured findings; avoid permanent raw source duplication; store source hashes, line/commit references and compact validated observations.
[O] Estimate daily changed commits, changeset sizes, API call counts, event growth and storage over 1/3/5 years; indefinite retention makes these operationally material.
#Heading3 5.4 Transactional boundaries [R]
Acquire/renew worker lease and transition task state in short Oracle transactions.
Persist inference attempt and validation decision before marking a task complete.
Update publication projection atomically with a new result version and ordered progress event (transactional outbox pattern recommended).
Advance a source collection watermark only after the retrieved source page/object versions are durably stored. Track analysis completion watermark separately; never skip unprocessed source changes because collection succeeded.
Immutable snapshots are created with fixed methodology, source cutoff and evidence set pointers; cannot be changed by later backfill or approvals.
#Heading2 6. Source integration and incremental synchronization
#Heading3 6.1 GitLab data acquisition [C/R/V]
Required evidence [C]: commits/changes, merge requests, reviews, pipelines, tests where accessible, developer attribution and project/group inclusion. [R] Use capability detection for GitLab version/edition and permissions; never assume every project exposes the same CI/test/review detail.
Proposed collection algorithm [R]: 1. Resolve selected projects and users, stable IDs, inclusion/exclusions and source capability registry. 2. For baseline, enumerate relevant projects and objects within configured date window, respecting pagination and API limits. 3. For delta, request objects updated after a stored source watermark with overlap window; also reconcile branch changes, force-pushes, MR revisions and late-added reviews. 4. Capture canonical immutable source-object version with fetched timestamp, last-updated timestamp, stable ID, SHA and fingerprint; validate source identity. 5. Match commits/MR authors/reviewers by GitLab user ID where available; verified identity aliases only when necessary; flag uncertain email authorship. 6. Produce normalized work units by source change and contributor activity; exclude vendor/generated boilerplate where detectable. 7. Only fetch targeted code/diffs when deterministic metadata suggests analysis is needed and permitted.
[V] GitLab’s official MR API supports updated_after and documented sorting/filtering; the installed GitLab version and API pagination semantics must be checked before implementation. See reference section.
#Heading3 6.2 SonarQube mapping [C/R/V]
Map Sonar project keys and branch/analysis identities to GitLab project/branch and, where possible, relevant commits.
Capture quality gate, issue categories, issue status/history, coverage and other measures available through the installed SonarQube edition/version.
Prevent attributing project-wide findings to every contributor; individual credit requires credible ownership or linked remediation evidence.
For historical changes, distinguish an issue newly detected on old code from a developer introducing or fixing that issue.
[V] Discover exact available APIs from the deployed SonarQube installation’s Web API documentation. Do not hardcode a public version’s contract as the local installation’s fact.
#Heading3 6.3 Delta semantics [C/R]
Missed schedules do not require immediate recovery, but next run reads all outstanding objects since durable source cursors [C].
Reconciliation handles amendments, review updates, changed Sonar findings, repository additions and source-history backfill [R].
Source collection status is not equivalent to analysis, scoring or publication completion [R].
A newly discovered old contribution is marked historical backfill, and its selective effect on current advisory state is separated from newly demonstrated competency [C].
No re-analysis for identical validated source/version/model/rule compatibility fingerprints [C].
#Heading2 7. AI orchestration and fallback
#Heading3 7.1 Hierarchical analysis DAG [C/R]
Level 1: source change/method/class/file observation; Level 2: MR/feature-level integration of implementation, test, review and security behavior; Level 3: developer-competency aggregation; Level 4: assessment scope result and publication.
Tasks have prerequisites, fingerprint, required model capability, source reference, status, priority, retry budget, origin run subscribers and method/model/prompt version. A complex task can depend on multiple verified lower-level units. [R] Separate deterministic prechecks and AI inference to avoid reexecuting AI for schema or source retrieval errors.
#Heading3 7.2 Primary Qwen3.8 adapter [C/V/R]
[C] Configurable HTTP endpoint, reported ~235K context capacity, maximum two global concurrent requests, intermittent connectivity, retries/backoff/circuit breaker, durable checkpoints, CPU fallback and selective primary reassessment.
[V] Confirm model ID, input/output protocol, streaming behavior, max output tokens, context limit as served, authentication, request ID support, cancellation semantics, latency and response formatting before setting final adapter contract.
[R] Implement a provider-neutral AI adapter with capability fields: endpoint, auth reference, model ID, context/max-output limits, structured output support, timeouts, permitted concurrency and inference telemetry. Use bounded prompt budgets even if a very large context is reported. Mask secrets and irrelevant personal information in prompts.
#Heading3 7.3 Reliability state machine [R]
PENDING → LEASED → RUNNING → VALIDATING → SUCCEEDED for success; RETRY_WAIT, FALLBACK_ELIGIBLE, FALLBACK_RUNNING, QUARANTINED, FAILED_TERMINAL, CANCELED for alternate states. Running tasks use short renewable worker leases; expired leases are reclaimable; same fingerprint cannot result in duplicate accepted observations.
Exponential backoff and retry count configurable [C].
Circuit breaker prevents repeated attempts while Qwen is unavailable [C].
CPU fallback executes only suitable tasks, never invents technical conclusions [C].
If both primary and fallback cannot produce validated evidence, retain incomplete/insufficient state [C].
When primary returns, selectively reassess uncertain/complex/high-impact fallback observations [C].
Preserve both model attempt histories and versions rather than hiding fallback provenance [C].
[R] A database-backed global inference slot lease (two slots maximum) ensures multiple workers/pods cannot each issue two Qwen requests. A lease protects application dispatch, not necessarily server inference completion after transport loss; request status lookup/cancel support remains to verify [V].
#Heading3 7.4 CPU fallback benchmarking [C]
Benchmark quantized sub-1B through 1B–3B candidates (exact candidates remain open) using representative Java, Spring Boot, Angular, Kafka, Oracle, CI/test/security analysis tasks. Assess correctness, citation/source grounding, contributor attribution, JSON/schema compliance, hallucination rate, peak RAM, CPU load, throughput and latency. Benchmark on an actual Core i5/16 GB Windows device and a representative OpenShift CPU container. Select the smallest/most accurate candidate satisfying the approved constraints; neither model size nor a specific runtime is preapproved.
[O] Dataset size, pass/fail thresholds, model IDs, quantization, runtime, core allotment, context sizes, local fallback concurrency, and acceptable task classes.
#Heading3 7.5 AI finding contract [R]
Each structured finding should include: source object/revision, exact line or bounded source span where available, contributor identity and contribution type, technology, competency, demonstrable technical action, complexity rationale, deterministic corroboration, confidence/limitations, attribution status, model/prompt version and validation outcome. A generated score without traceable evidence is never accepted.
Validator order: parse/schema → taxonomy ID and version → source ID/revision/span existence → contributor attribution → cross-check deterministic features → sufficiency/relevance → contradiction/duplicate checks → accepted observation or quarantined reason. Only accepted observations flow into scoring.
#Heading2 8. Technology-specific proficiency engine
#Heading3 8.1 Canonical dimensions [C]
Common principles, not identical cross-technology weights: implementation depth, quality, verification/testing, resilience/security, and breadth. Each technology supplies its own indicators, mandatory requirements and adjustable weighting through a governed hybrid rule engine (Oracle configurable parameters plus Java complex algorithms). No numerical weights approved.
#Heading3 8.2 Example taxonomy candidates [R, NOT APPROVED]
| Technology | Illustrative granular indicators (not approved scoring rules)
| Java | concurrency, collections/generics, exception design, performance, resource management, memory semantics
| Spring Boot | dependency injection, REST contracts, transaction boundaries, validation, security configuration, observability
| Kafka | partitions/ordering, consumer groups, manual ack, retries/DLQ, idempotency, lag/backpressure, schema evolution
| Oracle | schema design, query plans/indexing, transaction/isolation, SQL/PLSQL, partitioning, performance diagnosis
| Angular | components, RxJS/state, reactive forms, routing/guards, performance, testing, accessibility
| DevSecOps | CI design, secret handling, SAST/SCA remediation, secure delivery, supply-chain controls
| Testing | unit/integration/contract testing, deterministic fixtures, coverage quality, test isolation
[R] Distinguish evidence demonstrating an applied skill from code merely importing or referencing a library. Avoid awarding proficiency for repository ownership, generated tests, simple code churn or automatically generated scaffolding.
#Heading3 8.3 Scoring calculation conceptual contract [R]
First apply sufficiency gate: indicator coverage + depth + attribution + corroboration + evidence quality, all technology-specific [C]. A single substantial, strongly verified contribution can qualify [C]. If gate fails, return INSUFFICIENT_EVIDENCE with reason, not 0/10 [C].
If sufficient, deterministic rule implementations generate dimension-level contributions from accepted observations under a single methodology version.
Combine dimensions via approved technology-specific weights, bounded to 0–10; retain dimension breakdown and evidence references.
Analyze impact of multiple contributions without simply accumulating commit totals; repeated trivial evidence has limited marginal value, and different contribution types get separate credit [C/R].
Record changed advisory outcomes with reason code: NEW_DEMONSTRATION, EVIDENCE_CORRECTION, HISTORICAL_BACKFILL, SCOPE_CHANGE, METHODOLOGY_CHANGE, RECENCY_CONFIDENCE_ONLY, etc. [R].
Preserve historical snapshots; only current projection changes under reaggregation [C].
[O] Precise dimensions, weights, coverage thresholds, complexity normalization, aggregation formula, optional score rounding/display, technology-specific mandatory indicators and score calibration.
#Heading2 9. Evidence Confidence Index (ECI)
[C] Separate 0–100 metric, with configurable technology-specific dimensions and weights for evidence coverage, attribution reliability, independent corroboration, recency and validation quality; mandatory validation requirements, deterministic caps and explainable breakdown.
#Heading3 9.1 Conceptual formulation [R, not approved]
Compute a normalized score for each dimension based solely on valid observations.
Compute weighted, bounded ECI under the active ECI methodology version.
Apply mandatory validation failure outcome first; disallowed evidence cannot be rescued by good scores in other dimensions.
Apply configured confidence caps for unresolved attribution, limited corroboration or recency concerns.
Publish ECI, dimension contributions, applied caps, effective methodology version and evidence references.
No example percentage weights or threshold values are fixed by this package.
#Heading3 9.2 Aging and staffing semantics [C]
Historical demonstrated proficiency does not decay automatically with time. Evidence recency affects ECI, not the underlying demonstrated proficiency score. A high historical skill/low current ECI should remain visible, be flagged in staffing recommendations, and prompt verification before high-impact assignments; it is not an automatic exclusion. Managerial decisions remain human-owned.
#Heading3 9.3 Quality calibration [R]
Use a representative pilot to inspect score/ECI distributions, attribution failures, false confidence, missing evidence and explanations. Report low-Evidence-Confidence and Insufficient-Evidence cohorts separately, to avoid misleading averages.
#Heading2 10. Assessment states and historical progression
#Heading3 10.1 Assessment lifecycle [C/R]
DRAFT_SCOPE → QUEUED → COLLECTING → ANALYZING → VALIDATING → PARTIALLY_AVAILABLE → ADVISORY_COMPLETE → SNAPSHOT_FINALIZED (names proposed). Independent pause/cancel/retry states and optional official human review workflow. Controlled partial publication exposes only individually validated advisory results; aggregate run remains provisional until configured completeness criteria are met.
#Heading3 10.2 Immutable history policy [C]
A finalized assessment snapshot is never recalculated or overwritten, even when scoring methodology or AI model changes.
Methodology-change indicators warn that historical time series may be incomparable.
Current advisory state may be selectively recomputed from reusable observations when a new approved methodology activates, without touching previous snapshots.
Backfilled old evidence creates a new current advisory version with reason HISTORICAL_BACKFILL; it must not be depicted as new technical learning.
Maintain independent progression metrics: numeric proficiency, evidence breadth/depth, ECI, experience indicators and role-target attainment.
Every progression point permits evidence drill-down to the source reference and scoring explanation.
#Heading3 10.3 Role gaps and reporting [C/R]
Role-target proficiency is defined out of 10 [C].
Report target gap alongside ECI, date/scope/methodology, evidence sufficiency and data completeness.
Do not rank incomparable assessment scopes or methodologies as though identical [R].
Team/organization heatmaps should show the denominator and missing-evidence cohort [R].
Training suggestions identify evidence-backed competency gaps; do not assume absence of commits proves absence of skill [R].
#Heading2 11. REST API blueprint — contract inventory, no implementation
[R] Prefix candidate /api/v1. Version endpoints, use stable opaque IDs, pagination and filters, explicit authorization and idempotency for job commands. Final route naming not approved.
| Domain | Candidate endpoint or operation | Important request/response semantics
| Auth | POST /auth/login, POST /auth/logout, GET /auth/me | App-managed management identity, roles, session status; no passwords in logs
| Taxonomy | GET /taxonomy/technologies, GET /taxonomy/competencies | Versioned, paged; include indicator descriptions and status
| Skill governance | POST /skill-candidates, POST /skill-candidates/{id}/approve | SME permission, provenance, candidate-to-approved audit
| Developers/projects | GET /developers, GET /projects, GET /teams | Search, inclusion, mapping confidence, pagination
| Profiles | POST /assessment-profiles, POST /assessment-profiles/{id}/versions, POST /assessment-profiles/{id}/resolve | Fixed/dynamic selectors, preview resolved set and version
| Assessments | POST /assessments, GET /assessments/{id}, GET /assessments/{id}/scope | Source cutoff, date range, profile version, immutable actual scope
| Job controls | POST /assessments/{id}/pause|resume|cancel|retry|reprioritize | Permission, idempotency key, audit and job state response
| Progress | GET /assessments/{id}/events (SSE), GET /assessments/{id}/progress | Ordered event cursor and REST status fallback; gap recovery
| Current skills | GET /developers/{id}/competencies | Proficiency/ECI/sufficiency/methodology/scope/current status
| Evidence | GET /competency-results/{id}/evidence | Paginated validated observations, source references, contribution rationale
| Progression | GET /developers/{id}/progression | Snapshot intervals, method-change and scope/backfill reason codes
| Intelligence | GET /teams/{id}/heatmap, GET /role-gaps, GET /staffing-insights | Coverage, targets, ECI flags, no unsupported automatic disqualification
| Scoring config | GET/POST /methodologies, /methodologies/{id}/validate, /methodologies/{id}/approve | Draft→sample review→approval→activation; restricted rights
| AI config/ops | GET /ai/providers, GET /ops/jobs, GET /ops/health | Redacted settings, Qwen slot usage, fallback/queue/leases
| Reports | POST /reports/exports, GET /reports/exports/{id} | Explicit fields, masking, format, snapshot IDs, server-side RBAC and audit
| Audit | GET /audit/events | Restricted, searchable, immutable, indefinitely retained
#Heading3 11.1 Cross-cutting API conventions [R]
Standard validation/error codes: malformed request, insufficient privilege, invalid state transition, version conflict, scope mismatch, insufficient evidence, upstream unavailable, task deferred, report expired/unavailable (if applicable).
Avoid leaking GitLab tokens, prompts containing secrets, raw Qwen response bodies or source-code snippets through generic errors.
Require idempotency keys on assessment launch and control operations where retries may occur.
Return explicit status and provenance fields; no silent switch from provisional to official rating.
Long-running exports and assessments return job IDs instead of tying up HTTP request threads.
Enforce permissions in backend services and query filters, not only Angular route guards.
#Heading3 11.2 SSE reliability contract [C/R]
Events have stable globally ordered or per-run strictly ordered IDs, event type, run ID, timestamp, payload version and authorization scope.
Angular reconnects with cursor/last-event ID; REST polling returns authoritative status plus newest event cursor.
[R] Atomic snapshot+cursor handoff to avoid gaps between REST and SSE reconnect.
Keep transport independent of job execution. Closing browser never cancels jobs.
#Heading2 12. Angular management application design
#Heading3 12.1 Information architecture [R]
| Section | Screens/features
| Executive overview | Coverage KPIs, skills health, role-target gaps, assessment freshness, ECI distribution
| Assessment launcher | Choose developer × repository scope, time window, saved profile, preview, submit
| Profile administration | Fixed/dynamic selectors, version history, impact preview and execution snapshots
| Assessment operations | Live jobs, progress, dependency states, retries/fallback, pause/resume/cancel/reprioritize
| Skills inventory | Technology tree, competency heatmap, evidence coverage, insufficient-evidence indicators
| Developer detail | Technologies, 0–10 proficiency, ECI breakdown, recency, role targets, optional human ratings
| Evidence drill-down | Contribution types, exact GitLab/Sonar links, validator outcomes, score reasons, AI provenance
| Progression | Historical snapshots, evidence-linked deltas, methodology-change markers, scope differences
| Staffing/training | Candidate skills, current-confidence flags, role gaps, training priorities, grounded explanations
| Taxonomy governance | Technologies/competencies, Excel import/export, candidate approval
| Scoring governance | Versioned weights/indicators/rules, pilot samples, activation approvals
| Integrations & AI | Redacted endpoints, GitLab/Sonar connectivity, Qwen health, local fallback benchmark status
| Security & audit | Users, roles, permissions, session policies, security/configuration audit
| Reports | Excel/PDF selection, masking, scope, metadata and export history
[R] Provide compact but detailed drill-down: click a heatmap cell → current and historical score/ECI → dimension breakdown → accepted evidence → GitLab/Sonar source. Use visibly distinct states for INSUFFICIENT_EVIDENCE, PROVISIONAL, ADVISORY and optional OFFICIAL.
#Heading3 12.2 Frontend data safety [R]
Angular access guards improve UX but do not replace server RBAC.
Redact secrets and raw source code from browser state unless an explicitly authorized operation requires limited contextual excerpts.
Export defaults exclude raw source and include scope/methodology metadata [C].
Use virtual scrolling/server pagination for large evidence collections.
Treat the SSE stream as a convenience, not as authoritative assessment state.
#Heading2 13. Security, privacy, audit and retention
#Heading3 13.1 Approved baseline [C]
Management-only account access; all authorized management users can see all developer assessments.
Granular RBAC for view, execute, profile, taxonomy, model, integration credentials, methodology approval, optional official rating and export.
Application-managed authentication; dedicated least-privilege GitLab/Sonar service identities.
Protected credentials, session controls, comprehensive security auditing.
No external source-code transmission; source cache is temporary.
Persistent assessment/evidence/methodology/operational records retained indefinitely [C], except where mandatory deletion/retention law or organizational rules override.
#Heading3 13.2 Security design recommendations [R]
Password hashing using current recommended adaptive algorithm and configurable policy, session rotation and brute-force protection.
CSRF protection as appropriate to chosen browser auth mode; HttpOnly, Secure, SameSite cookies and appropriate CORS restriction.
Store encrypted integration secrets using approved host/KMS facilities or an approved secrets manager; never plaintext Oracle columns or UI round-trip values.
SQL injection, cross-site scripting, malicious data from source comments/prompts and prompt-injection hardening; LLM-generated content must be treated as untrusted data.
Service egress allowlists, TLS where available, protected temporary workspaces, no permanent privileged repository clones.
Audit actor, action, resource, prior/new version IDs, outcome, reason and time; redact content that would expose credentials or source code.
Avoid using automated scores as employment decisions without appropriate human judgment and organizational governance.
#Heading3 13.3 Indefinite retention implications [R/O]
Logical immutable history vs physical backup immutability are different requirements; confirm backup/restore and legal hold policies [O].
Design storage growth and index maintenance; indefinite audit/AI logs can become larger than scores.
Provide controlled administrative retention exceptions when required by law without silently changing historical reports.
Maintain evidence-link state when external GitLab or Sonar repositories/analyses are deleted or access revoked. A stored validated observation can still be historically true, but original external link may become unavailable.
#Heading2 14. Observability and operations
#Heading3 14.1 Confirmed observability [C]
Track Qwen API health, requests in flight (global two), retries, circuit-breaker state, fallback invocation, CPU/RAM, processing queue, task checkpoints, validation failures, scoring evidence quality, sync coverage and overall assessment progress.
#Heading3 14.2 Recommended metrics [R]
Collection: per-source watermark age, new/modified objects, API errors and throttling.
AI: request/response counts, timeout rate, circuit state, token/resource usage where exposed, model/version, local inference latency, fallback rate, accepted/quarantined result rate.
Assessment: tasks by status, queue age, retry count, share/deduplication hit rate, score completeness, insufficient-evidence cohort, publication lag.
DB: pool wait, critical query latency, table/index growth, lease contention, disk capacity, export job durations.
Dashboard: API latency, SSE disconnects/replays, polling fallback rates.
Security: authentication failures, export actions, configuration/approval changes, denied operations.
[O] Alert thresholds, log detail vs privacy, dashboard technology, telemetry destination and infrastructure monitoring constraints are not approved. Persistent operations records follow the indefinite retention decision; temporary caches do not.
#Heading2 15. Performance and capacity approach
[C] 51–250 developers, 101–500 repositories, adaptive CPU/RAM/API-aware processing, Windows Core i5/16 GB RAM and OpenShift CPU-only compatibility, Qwen global two requests. User prioritizes correctness and best-effort batch execution over guaranteed nightly completion.
[R] Two workload classes: (1) interactive management/API/report queries; (2) background ingestion/AI/scoring. Reserve a desktop responsiveness budget and throttle worker dispatch using host free memory/CPU, queue pressure and Qwen latency. Avoid materializing all repository diffs in RAM; stream/paginate and analyze bounded tasks. Server-scale pod resources depend on measurement.
[O] CPU core allocation, available RAM after other desktop applications, local AI peak RAM, Oracle connection pool size, baseline run-duration targets, nightly delta distribution, GitLab rate limits, number of active users, report P95 targets, network bandwidth and storage growth.
#Heading2 16. Implementation roadmap and backlog (no coding started)
These are ordered work packages for a later separately authorized development phase. Acceptance criteria below are design targets, not proof of execution.
| Phase | Workstream | Key deliverables | Exit evidence
| P0 | Environment and API discovery | Verify GitLab/Sonar versions and Qwen contract; Windows/OpenShift/Oracle access; sample data | Signed integration capability inventory
| P1 | Foundation and security | Modular Java/Spring Boot architecture, Angular shell, Oracle logical/physical design, app-managed users and RBAC | Authentication/authorization and connectivity demonstrated
| P2 | Source ingestion | GitLab/Sonar connectors, developer identity mapping, baseline and delta sync, cursors, exclusions | Reproducible source evidence with attribution
| P3 | Durable task engine | Oracle-backed DAG, task sharing, global slots, pause/retry/cancel, resource controller, SSE | Fail/restart/duplicate/cancel behavior verified
| P4 | AI evidence analysis | Primary Qwen adapter, strict finding validation, CPU benchmark/fallback, quarantine and selective reassessment | Traceable validated observations and benchmark report
| P5 | Taxonomy/scoring/ECI | Governed taxonomy, methodology versioning, sufficiency, scoring, ECI caps and explanations | Sample results demonstrably evidence-backed
| P6 | Assessment and history | Saved profiles, scope resolution, current projections, historical snapshots, backfill, method changes | Immutability and progression comparisons verified
| P7 | Analytics and reports | Angular dashboard, role gaps, heatmaps, evidence drill-down, staffing, governed Excel/PDF | Management workflow and RBAC export demo
| P8 | Functional pilot and release | Representative project pilot, sampled evaluation, targeted corrections, Windows and OpenShift deployment validation | Core functionality accepted; remaining limitations documented
[R] Use vertical integration slices rather than implementing all data tables or all UI screens before validating any end-to-end evidence flow. A first integrated slice: one developer + one repository + one competency → validated evidence → score/ECI → UI drill-down → immutable snapshot. Expand after that is correct.
#Heading3 16.1 Definition of ready for coding [R]
User explicitly authorizes application development, separately from approval of this design package.
Verify all minimum necessary external API contracts, access methods and credentials management.
Approve initial technologies/competencies and pilot repositories.
Establish rules for open numerical scoring/ECI parameters; prototypes may use clearly marked experimental settings, never falsely approved production weights.
Confirm physical database schema naming/privileges and deployment target availability.
#Heading2 17. Functional acceptance test catalog
These are proposed tests consistent with Q74 functional acceptance rather than mandatory enterprise-scale certification.
| ID | Test scenario | Expected result
| FAT-01 | Developer in multiple repositories | All selected attributable work aggregates under one canonical developer
| FAT-02 | Configurable historical baseline | Records only the selected history window and freezes run scope
| FAT-03 | Missed daily scheduled run | Next run retrieves outstanding changes without mandatory immediate catch-up
| FAT-04 | On-demand targeted delta | Only relevant missing/changed/invalidated evidence processed
| FAT-05 | Two runs share identical AI work | Single compatible pending/completed task; independent run publication; no double credit
| FAT-06 | Cancel one subscriber run | Shared task retained if another run still needs it
| FAT-07 | Qwen API unavailable | Bounded retries/circuit breaker, eligible local fallback, durable task state
| FAT-08 | Qwen becomes available | Selective complex/uncertain fallback reassessment; provenance preserved
| FAT-09 | Source reference fabricated by model | Validator quarantines result; no proficiency impact
| FAT-10 | Insufficient evidence | No numeric proficiency rating; clear explanation and coverage
| FAT-11 | One complex verified contribution | Can satisfy technology-specific sufficiency when the rules allow
| FAT-12 | Old evidence with no recent corroboration | Proficiency preserved; ECI/recency indicates reduced currency
| FAT-13 | Historical evidence backfill | Only affected current advisory state recalculated, reason labeled, original snapshots unchanged
| FAT-14 | Methodology weight change | Selective reaggregation from compatible evidence; old snapshot untouched; method-change marker
| FAT-15 | Two versions in progression | Historical series explicitly discloses methodology differences
| FAT-16 | Provisional partial publication | Only validated competency results visible; assessment overall provisional
| FAT-17 | Optional human rating absent | Automated advisory assessment proceeds normally
| FAT-18 | Optional official rating used | Requires configured human approval; distinct from AI advisory result
| FAT-19 | SSE connection lost | Dashboard recovers through REST polling/replay; job continues
| FAT-20 | Windows memory pressure | Worker throttles and UI remains responsive within agreed resource limits
| FAT-21 | RBAC report-only management user | Can view permitted results but cannot modify scoring/credentials/approve/export unless granted
| FAT-22 | Excel/PDF export | Includes approved fields, labels, methodology metadata, masking and audit; excludes raw code by default
| FAT-23 | Repeated execution after checkpoint | No lost source changes or duplicate accepted observations
| FAT-24 | Pilot sampled scoring review | Sampled scores, explanations and attribution inspected; findings documented and corrected where necessary
| FAT-25 | Persistent history retention | No automatic age-based deletion of persistent audit/assessment records
[O] Exact test fixtures, acceptable tolerances, thresholds, automated test tools and approval/sign-off authority.
#Heading2 18. Architecture decision register (condensed Q1–Q75 traceability)
The following is a decision crosswalk, not a verbatim transcript. It preserves the agreed functional meaning; source discussion should be used if an exact phrase is needed.
| Q | Confirmed decision
| 1–4 | Self-managed GitLab; standardized technology/competency taxonomy; configurable assessment period
| 5–7 | Broad GitLab engineering evidence; one GitLab account per developer; configurable project/repo inclusions and exclusions
| 8–10 | SonarQube integration; independent self vs automated ratings; hybrid deterministic + lightweight AI scoring
| 11–14 | Windows/Linux/OpenShift compatibility; 51–250 developers and 101–500 repositories; incremental and scheduled/on-demand execution; immutable versioned snapshots
| 15–18 | Automated rating advisory; configurable human approval where official ratings used; management-only visibility; comprehensive competency management
| 19–22 | Role targets; evidence-linked proficiency progression; configurable cadence; common scoring principles with technology-specific rules and deep evidence drill-down
| 23–26 | Immutable derived evidence without permanent source checkouts; Oracle; server-hosted DB; direct internal connectivity
| 27–30 | Dedicated least-privilege integration accounts; application-managed management login; organization-wide management visibility with restricted edits; Excel-backed taxonomy administration
| 31–35 | SME-approved emerging skills; contextual AI-code handling; no score with insufficient evidence; technology-specific sufficiency; contribution-specific attribution
| 36–40 | Extensive AI source analysis; Qwen primary/CPU local fallback; selective primary reassessment; hierarchical checkpoints; adaptive scheduling
| 41–45 | Comprehensive observability; benchmark-selected fallback; strict AI validation; numerical independent ECI; original snapshots immutable, no historical recalculation
| 46 | Comprehensive management intelligence and Excel/PDF
| 47 | Angular SPA with Spring Boot REST APIs
| 48 | SSE + REST fallback + persistent event replay
| 49 | Advanced job controls, prioritization, dependency-aware execution and audit
| 50 | Controlled partial advisory publication; assess projects/repositories or developers
| 51 | Developer × repository selection with reusable saved profiles (latest selection Option C supersedes earlier Option B)
| 52 | Versioned fixed/dynamic profiles with exact resolved run scope
| 53 | Full historical baseline once; scheduled and targeted on-demand deltas; global compatible task deduplication
| 54 | Best-effort scheduler; miss allowed; next execution processes outstanding changes
| 55 | 6/12/24 months, custom period or all-history baseline
| 56 | Selective historical backfill reaggregation of current advisory competencies only
| 57 | No automatic proficiency decay; recency affects separate confidence
| 58 | Flag low-current-confidence skills in staffing; recommend verification for high-impact assignments
| 59 | No mandatory individual technical verification in production; pre-production methodology review; optional human/official rating clarification
| 60 | Representative project pilot, with optional human comparison where available
| 61 | Sample-based manual review of automated scores, evidence explanation and attribution; human ratings optional
| 62 | Versioned methodology changes, sampled validation, approval, prospective activation
| 63 | Selective reaggregation of affected current advisory state, reuse compatible evidence; historical snapshots preserved
| 64 | Hybrid Oracle-configurable scoring and version-controlled Java algorithms; Angular parameter administration
| 65 | Common scoring principles with technology-specific dimensions, indicators, criteria and configurable weights
| 66 | Technology-specific multidimensional evidence sufficiency, including potentially one substantial verified contribution
| 67 | Technology-configurable ECI dimensions/weights, deterministic caps, mandatory safeguards, explanations
| 68 | Benchmark CPU fallback across model sizes/quantization using accuracy, attribution, schema compliance, CPU latency and RAM
| 69 | Qwen resilience: timeouts, bounded exponential retries, circuit breaker, global concurrency 2, fallback, selective reassessment
| 70 | Indefinite persistent derived assessment and operational retention; temporary source caches still temporary
| 71 | Granular management RBAC, protected credentials, sessions, audits and distinct export rights
| 72 | Adaptive resource control on CPU/RAM/queue/API with admin-configurable maximums and responsive UI
| 73 | Governed Excel/PDF exports with field control, optional masking, audit, scope/method labels; no raw code by default
| 74 | Functional acceptance of core application capabilities; representative project pilot preserved
| 75 | Comprehensive engineering design package, followed by user approval before any code/DDL/scaffolding
#Heading2 19. Open decision and verification register
| ID | Unresolved item | Consequence | Proposed resolution owner/time
| O-01 | Precise Qwen3.8 model ID, serving runtime, HTTP schema, actual context and streaming contract | Prompt/adapter compatibility | Integration discovery, before AI implementation
| O-02 | Qwen API auth, timeout/cancellation/idempotent request lookup support | Retry safety and credential protection | Integration discovery
| O-03 | GitLab server version, edition, permissions, API rate limits and identity mapping | Evidence completeness | Source connector design
| O-04 | SonarQube deployed version/edition and Web API capability matrix | Reliable quality/security attribution | Source connector design
| O-05 | Local CPU candidate models, quantization, runtime, acceptance benchmark | Fallback performance and integrity | Benchmark phase
| O-06 | Technology catalog, competency indicator details, scoring weights | Scores not mathematically final | SME methodology design and pilot
| O-07 | Sufficiency thresholds and accepted corroboration rules | When score is allowed | SME methodology design
| O-08 | ECI formula, dimension weights, cap values and validation threshold | Confidence comparability | SME pilot + method approval
| O-09 | Oracle physical schema, grant model, backup, storage sizing, index design, partitioning availability | DB deployability/performance | Database design/DBA review
| O-10 | Required CPU/RAM, local concurrency and background resource thresholds | Windows/OpenShift budgets | Benchmark and resource testing
| O-11 | Runtime session security policy, secret store/TLS proxy, audit content handling | Security deployment readiness | Security architecture review
| O-12 | Completeness/publication criteria for partial advisory vs full advisory completion | Misleading partial results | Assessment workflow design
| O-13 | Report field permissions, masking policy, binary export retention | Data governance | RBAC/report design
| O-14 | Pilot sample selection, sampled discrepancy severity, methodology approval authority | Functional acceptance quality | Pre-production pilot
| O-15 | How to operate one Oracle-backed shared queue across Windows and OpenShift deployments; process ownership | Multiple installations coordination | Deployment design
| O-16 | External link longevity when source GitLab/Sonar evidence disappears | Long-term audit explainability | Evidence-retention design
| O-17 | Data classification, employee-data governance, mandatory deletion exceptions | Legal/policy conformance | Organizational policy review
| O-18 | UI/API/report P95 targets, concurrency and storage projections | Capacity and performance planning | Early benchmark
No items above have been silently filled with assumptions. Any default values used in prototyping must be labeled provisional, versioned, and not described as production approved.
#Heading2 20. Risk register and mitigations
| Risk | Impact | Design mitigation
| GitLab activity mistaken for proficiency | Biased/invalid score | Technical depth + corroboration + sufficient evidence; count not proxy
| AI hallucination or prompt injection in source/comments | False skill attribution, data risk | Strict schema/source checks, source treated as untrusted, quarantine
| Developer identity ambiguity | Wrong person’s rating | Stable user IDs, verified aliases, confidence flags
| Shared task cancellation | Broken assessment runs | Task subscribers and reference-aware cancellation
| Qwen outage with global limit two | Delayed baseline/delta | Circuit breaker, checkpoint, eligible CPU fallback and selective reassessment
| Low-resource Windows device stalls | Poor usability | Adaptive scheduling, worker separation, bounded memory
| Mixed methodology scores | Misleading progression | Version-aware reaggregation and method-change indicators
| Late historical evidence looks like skill growth | Incorrect management interpretation | Backfill reason codes, unchanged historical snapshots
| Project-only result treated as overall skill | Invalid staffing insights | Explicit scope labels and coverage
| No recent activity mistaken for incompetence | Unfair management decisions | No time-based score decay; independent recency/ECI
| Indefinite retention increases Oracle cost | DB/storage exhaustion | Capacity forecasting, monitoring, indexes, backup design
| Plain HTTP inference carries sensitive source | Confidentiality exposure | Internal proxy/TLS or approved network control/risk exception
| Excel export leaks individual data | Data exfiltration | Separate export RBAC, masking and auditing
| Historical GitLab links become inaccessible | Reduced explainability | Retained derived observation and explicit link-unavailable state
#Heading2 21. External references and verification boundaries
Official sources consulted for architecture feasibility only; they do not verify the user’s specific installations:
GitLab merge request REST API, including updated-after filters: https://docs.gitlab.com/api/merge_requests/
GitLab commits API: https://docs.gitlab.com/api/commits/
SonarQube Server Web API documentation (version-specific reference): https://docs.sonarsource.com/sonarqube-server/2026.1/extension-guide/web-api
Spring Boot 4 system requirements and Java compatibility: https://docs.spring.io/spring-boot/4.0/system-requirements.html
Oracle 19c partitioning and index design: https://docs.oracle.com/en/database/oracle/oracle-database/19/vldbg/partition-concepts.html
Verification rule: Public API specifications show potential integration methods; they do not establish the user’s GitLab/SonarQube capabilities, credentials, licensing, API shape or Qwen model contract. These remain open until inspected in the authorized on-premises environment.
#Heading2 22. Review and approval gates
Gate A — Architecture review: Review this document, the confirmed-vs-proposed distinctions, non-goals, integration dependencies and 18 open items. Approval of the document alone does not authorize code.
Gate B — Detailed design and external contract verification: Confirm exact API models, reference repositories, resource budgets, pilot scope, method configuration and Oracle physical design.
Gate C — Explicit development authorization: The user expressly authorizes the start of executable application implementation, database DDL and scaffolding. This authorization has not been granted.
Gate D — Representative pilot and functional acceptance: Exercise the core workflows and sampled assessment verification described in this package; approve production under the Q74 functional acceptance policy.
End of engineering design package v1.0.Status: Prepared for review; all 75 discovery decisions included in decision crosswalk. No executable application code, Oracle DDL or scaffolding has been produced.
#Heading2 23. Detailed requirements traceability and component responsibility matrix
The companion PRD is the authoritative product requirements inventory (PR-F001–PR-F050; PR-N001–PR-N015). This design elaborates their implementation contracts without silently promoting a recommendation into an approved decision.
| Requirement family | Product requirement IDs | Proposed owning components | Primary persistent records | Acceptance trace
| Integration and identity | F001–F003, F010–F011, F046 | GitLab/Sonar connectors, Identity Resolver, Source Catalog | Developer, SourceProject, SourceRevision, SyncCursor | AT-01, AT-03
| Skills taxonomy and role targets | F004–F006, F033, F048 | Taxonomy Administration, Methodology Registry | TaxonomyVersion, Competency, Indicator, RoleTarget, Candidate | AT-14, AT-20
| Scope and profiles | F007–F009, F047 | Profile Service, Scope Resolver | ProfileVersion, RunScope, AssessmentRun | AT-02, AT-03
| Delta and orchestration | F012–F016, F036, F044 | Delta Collector, Shared Task Registry, Adaptive Dispatcher, Event Stream | SourceCursor, Task, TaskSubscriber, JobEvent | AT-04, AT-06, AT-16, AT-19
| AI and attribution | F017–F023 | Qwen Adapter, CPU Fallback Adapter, Evidence Validator, Attribution Engine | InferenceAttempt, Observation, Attribution, Validation | AT-07, AT-08, AT-10
| Proficiency and confidence | F024–F028, F035, F049 | Sufficiency Gate, Score Engine, ECI Engine, Change Explainer | ScoreContribution, EciBreakdown, CurrentAdvisory | AT-09, AT-11, AT-12, AT-22
| Publication, progression and optional ratings | F029–F032, F034, F050 | Publication Service, Snapshot Service, Analytics Projections | Snapshot, SnapshotCompetency, HumanRating | AT-13, AT-14, AT-15
| Governance and reporting | F037–F043, F045 | Security/RBAC, Export Service, Audit Service, Method Approval | UserRole, Permission, ExportAudit, MethodApproval | AT-17, AT-18, AT-21
#Heading2 24. Detailed use-case contracts and exception paths
#Heading3 UC-01 — Configure sources and synchronize identities
Actors: integration administrator; automated collector. Preconditions: permitted GitLab/SonarQube endpoints and least-privilege credentials exist. Trigger: connection test, scheduled discovery or manual source refresh. Main outcome: GitLab users and projects are registered against stable source identifiers; Sonar project mappings and data availability are known. Exception paths: 401/403 produces a permission failure rather than an empty source; 429/backoff does not advance the synchronization cursor; duplicate emails without stable GitLab matching remain unresolved; deleted/renamed projects preserve original source identity and linkage. Audit: connection/configuration changes and collection batch results. Postcondition: only verified source records are eligible for attribution.
#Heading3 UC-02 — Version a fixed/dynamic assessment profile
Actors: authorized management operator. Preconditions: developer/project catalog available. Trigger: create/edit profile. Main outcome: profile version captures fixed selections or dynamic selection criteria, excluded projects, evaluation window defaults and referenced methodology. At execution, resolver persists a frozen list of developer and project IDs. Exceptions: unavailable or unauthorized project is recorded as excluded/inaccessible with coverage warning; edit of an active profile creates a new version, never mutates a past run. Postcondition: each run can reconstruct its intended and actually resolved scope.
#Heading3 UC-03 — Initialize historical baseline
Actors: assessment operator; orchestration service. Preconditions: valid source profile, model configuration and Oracle connectivity. Trigger: start baseline. Main outcome: source objects within configured 6/12/24-month, custom or all-history window are acquired, attributed, analyzed, validated and aggregated. Exceptions: missing source objects become coverage gaps, not zero competence; Qwen outage follows primary resilience policy; optional CPU fallback used only for eligible units; restart resumes checkpoints. Publication: only validated findings; overall completeness is explicit. Postcondition: immutable finalized snapshot only after agreed completion gates; mutable current advisory projection separately updated.
#Heading3 UC-04 — Scheduled incremental synchronization
Actors: best-effort scheduler; collector. Trigger: configured time while runtime available. Main outcome: source APIs return new or modified evidence since successful source cursor; source revisions are normalized, deduplicated and processed. Exceptions: missed execution is not backfilled as a separate job, but next run covers outstanding changes; source request failure does not advance the unsuccessful cursor; source timestamp granularity and rebase force-push require overlap/revision reconciliation. Postcondition: newly accepted technical observations update only affected current aggregates.
#Heading3 UC-05 — On-demand developer/repository delta
Actors: authorized management operator. Trigger: manual action from developer or project page. Main outcome: resolve specific scope, collect targeted changed/missing evidence, subscribe to compatible shared tasks and publish independent run results. Exceptions: shared task cancel from other run does not interrupt this run; analysis task whose source object changed is invalidated by fingerprint. Postcondition: scope-specific reporting with no claim of broader coverage.
#Heading3 UC-06 — Attribution and AI-assisted technical observation
Actors: source parser, model adapter, validator. Trigger: new normalized change/task. Main outcome: produce identified engineering activity, technology/competency indicators, complexity/context, corroborating evidence and developer attribution. Mandatory validation: valid source revision, source line/path or artifact pointer, accepted taxonomy version, correct developer identity, schema and contradiction checks. Exceptions: generated/vendor code is excluded; unsupported source reference quarantined; MR review does not automatically grant implementation credit. Postcondition: accepted observation only after verification, or quarantine with reason code.
#Heading3 UC-07 — Publish current advisory score and ECI
Actors: scorer, ECI service, publication service. Trigger: accepted observation or methodology-impact event. Main outcome: evaluate technology-specific sufficiency, calculate 0–10 only when eligible, calculate separate ECI 0–100 with dimension breakdown and caps, and produce score change explanation. Exceptions: missing mandatory evidence prevents numeric proficiency; time passing without work does not automatically reduce proficiency; scope and methodology mismatches trigger warnings. Postcondition: current advisory projection updated; historic finalized snapshot unchanged.
#Heading3 UC-08 — Historical backfill or methodology migration
Actors: collector/methodology administrator; impact analyzer. Trigger: new repository with older evidence, revised source history or approved methodology version. Main outcome: compute impacted developer/competency dependencies, reuse compatible validated observations, rerun AI only for incompatible findings, selectively reaggregate current advisory state. Exceptions: reason code differentiates newly discovered past work from contemporary learning and from methodology-driven movements. Postcondition: prior immutable snapshots unchanged; new current advisory carries proper version and explanation.
#Heading3 UC-09 — Governance, reporting and export
Actors: authorized management user; export service. Preconditions: session and permission checks. Trigger: dashboard or export action. Main outcome: filtered rows under permitted fields; Excel/PDF labels scope, date range, advisory/provisional/optional official rating, ECI and methodology version. Exceptions: export denied if permission absent even when view allowed; raw source excluded by default; invalid masking/field combinations rejected. Postcondition: export audit includes actor, filters, object/version and outcome; no secret or raw code leakage.
#Heading2 25. Proposed data dictionary and invariants (no SQL DDL)
#Heading3 25.1 Key identifiers and fields
| Logical entity | Proposed required fields | Integrity and lifecycle rule
| Developer | internalDeveloperId, gitlabInstanceId, gitlabUserId, aliases, status | Stable GitLab user ID preferred; aliases verified and versioned
| Project | internalProjectId, gitlabInstanceId, gitlabProjectId, namespace, status | External project ID stable despite renames
| SonarProjectLink | gitlabProjectId, sonarProjectKey, effectiveFrom, status | Mapping coverage/version documented; ambiguous links rejected
| ScopeProfile | profileId, name, owner, mode, currentVersion | Edits create new profile version
| ProfileVersion | profileVersionId, selectors, exclusions, defaultWindow, createdBy | Immutable once used by a run
| AssessmentRun | runId, profileVersionId, runType, cutoff, methodVersionId, status | Resolved scope frozen at start
| RunScopeMember | runId, developerId/projectId, inclusionReason, resolutionTimestamp | No post-start mutation; separate records for dev and repo
| SourceObjectVersion | sourceObjectId, externalId, revision/fingerprint, eventTime, updatedTime | Unique source identity/revision; supersession tracked
| SyncCursor | sourceId, cursorType, lastSuccessfulValue, overlapBoundary, status | Advance only after durable acquisition consistent with collection guarantees
| EvidenceObservation | observationId, sourceVersionId, actorId, contributionType, indicators, validationStatus | Accepted records immutable; correction via new record + relation
| EvidenceReference | evidenceId, sourceSystem, projectId, objectId, revision, pathOrLocation | Exact revision/source provenance; URL retrieval best effort
| ModelConfigVersion | modelVersionId, modelIdentifier, endpointRef, promptVersion, schemaVersion | Model name/contract verified before production
| AnalysisTask | taskId, compatibilityFingerprint, taskType, leaseStatus, priority, dependencyCount | Shared globally for compatible computation; durable state
| TaskSubscriber | taskId, runId, subscriptionStatus | Cancel one run without deleting needed shared task
| TaskAttempt | attemptId, taskId, inferenceMode, status, token/latency metrics, failureReason | Distinguish timeout uncertainty from confirmed rejection
| MethodVersion | methodologyId, taxonomyVersionId, status, activation, approver | Approved version only active prospectively
| SufficiencyResult | developerId, competencyId, scopeId, methodId, met, explanation | No numeric score unless eligible
| CompetencyScore | developerId, competencyId, scopeId, proficiencyNullable, methodId, ECI, status | Missing score ≠ zero; scope/method mandatory
| EciDimension | scoreId, dimensionId, weightVersion, observedValue, capReason | Explanation complete, numeric caps governed
| HistoricalSnapshot | snapshotId, runId, finalizedAt, scopeFingerprint, methodVersion | Append-only after finalization
| ProgressEvent | eventSequence, runId, eventType, state, createdAt | Ordered replay within run and authorization boundary
| SecurityAudit | auditId, actorId, action, targetId, time, outcome, correlationId | Retained indefinitely under selected policy
| ExportAudit | requestId, actorId, format, fieldSet, filters, maskPolicy, snapshotIds, outcome | Source code excluded from ordinary export
#Heading3 25.2 Canonical score invariants
Published numeric proficiency belongs to a unique tuple (developer, competency, scope, methodology version, as-of state) and uses validated observations only.
Numeric proficiency may be absent; when absent the UI must show an explanatory status rather than 0/10.
ECI is separate from proficiency, has an explicit dimension breakdown, and cannot override a failed sufficiency gate.
Every accepted observation carries a source reference and accepted developer attribution; unsupported claims are quarantined.
The current advisory record is allowed to evolve; an immutable finalized snapshot is never updated in place.
A historical backfill, methodology change, or late Sonar finding has its own causal change reason, not “new skill demonstrated”.
A source-revision hash or compatibility key must include enough semantic context to prevent inappropriate cross-methodology/model reuse.
The registry must make shared task subscriptions reference-aware: one run cannot accidentally terminate another run’s required work.
Validated derived evidence is retained persistently; temporary repositories and secrets are not permanently stored in operational logs.
Different project scopes may produce different scores for the same developer; management must be able to see the coverage distinction.
#Heading3 25.3 Consistency and transaction requirements
[P] Recommended commit boundaries: save normalized source version + acquisition cursor atomically where feasible; record accepted evidence + validation outcome as one durable unit; update current advisory projection transactionally with score/ECI explanation; write historical snapshot + child results as one finalize transaction; create export audit before report build and update outcome after. Backfill or methodology migration should not expose half-reaggregated current states as complete. Exact Oracle isolation/locking strategy remains [O].
#Heading2 26. REST interface catalog: field and behavior contracts
The paths below are design candidates [P], not deployed APIs. Request/response types are described rather than generated as code or OpenAPI source.
| Method and candidate path | Purpose | Representative request fields | Response content and failure semantics
| POST /api/v1/session/login | Authenticate management user | username, password | Session identity; invalid credentials generic 401
| GET /api/v1/session/me | Return permissions and session | none | Authorized role/permission identifiers, not secrets
| GET /api/v1/developers | Search developer directory | team, technology, active, paging | Canonical developers, identity confidence and coverage
| GET /api/v1/developers/{id}/skills | Read skill matrix | scope, method, asOf | Proficiency nullable, ECI, sufficiency, recency, status, target
| GET /api/v1/developers/{id}/progression | Read historical series | competency, period, scope | Immutable snapshot points, method-change warnings and reasons
| GET /api/v1/evidence/{id} | Drill into evidence | evidenceId | Source revision, contribution, validation, attribution, links
| GET /api/v1/projects | Find selected repositories | group/project/search | Stable GitLab project ID and source link status
| GET/POST /api/v1/profiles | Manage saved profiles | selectors, exclusions, mode | Version ID and draft/active state
| POST /api/v1/assessments | Create scoped assessment | profileVersion or adHocScope, window, runType | Run ID, resolved scope preview and initial state
| POST /api/v1/assessments/{id}/actions | Job controls | action, reason, priority optional | New state and audit correlation ID
| GET /api/v1/assessments/{id}/status | Recover progress | none | Progress by stage, lastEventSequence and completeness
| GET /api/v1/assessments/{id}/events | SSE/replay | sinceEventSequence | Ordered accessible events, replay gap indicator if necessary
| GET /api/v1/methodologies | List method versions | status, technology | Version, approval, activation and impacted competencies
| POST /api/v1/methodologies/{id}/validate | Sample validation | sampleScope, notes | Pilot job/run reference, findings summary
| POST /api/v1/methodologies/{id}/activate | Approve and activate | approvalReason, effectiveTime | Activated version; audit record; unauthorized 403
| GET/POST /api/v1/taxonomy | Browse/administer skills | version, technology, proposed changes | Approved/candidate state, conflicts and version
| GET /api/v1/analytics/heatmap | Team/project competency coverage | team, scope, period, method | Aggregates with evidence coverage and confidence
| GET /api/v1/analytics/role-gaps | Role target attainment | role, team, assessment | Gaps, target and qualification markers
| POST /api/v1/reports/exports | Request Excel/PDF report | reportType, filters, fields, format, mask | Export job ID; 403 if export right absent
| GET /api/v1/reports/exports/{id} | Fetch authorized report/status | export ID | Download only to authorized actor; audited access
| GET /api/v1/ops/ai-status | Observe Qwen/fallback | none | Health, breaker state, queue, max global concurrency
| GET /api/v1/ops/audit | Query audit | actor, event type, time | Permission-filtered immutable audit records
#Heading3 26.1 General API policies [P]
Every management endpoint requires server-side authorization; Angular route hiding is only convenience.
Use consistent API versioning, pagination, server-side filtering and maximum page sizes.
Carry a request correlation ID into background tasks, evidence records and export audits.
Mutating operations require a reason for sensitive actions where governance indicates.
Return a typed error with code, human-readable explanation, correlation ID and retryability when appropriate; avoid leaking integration credentials or source code.
Use optimistic concurrency/version conflict responses for editable profile and methodology configuration.
For expensive report/analysis requests, respond with a durable job reference and track asynchronously; never block HTTP through full AI analysis.
#Heading3 26.2 SSE and snapshot recovery behavior [C/P]
On subscription, return authorized run events ordered by a stable sequence. If the connection drops, Angular uses the latest sequence and REST status snapshot to reconcile state; the frontend must not assume event delivery is exactly-once. If replay history is unavailable or authorization changed, the UI retrieves a canonical status snapshot rather than inventing events. Assessment workers must not depend on the browser connection.
#Heading2 27. Detailed orchestration and AI processing decisions
#Heading3 27.1 Task graph (conceptual)
Scope resolution → source synchronization → canonical change identification → technical extraction/attribution → deterministic checks → primary/fallback inference → response validation → competence mapping → sufficiency gate → proficiency + ECI → current advisory publication → optional finalized snapshot.
Tasks can split from change/method/class/file into MR/feature and developer competency aggregations. Repeated analysis should reuse the smallest compatible already accepted task. Dependency edges and subscriber runs must be recorded in Oracle.
#Heading3 27.2 Global primary concurrency and retries
[C] All application instances combined must never exceed two active Qwen API requests. [P] A database-backed lease/semaphore with expiration and renewal is a candidate implementation, with network interruption and process-crash handling. Retryable timeouts/429/5xx follow bounded exponential backoff and circuit breaking; non-retryable auth/schema failures are surfaced for intervention. Local fallback operates under separately configured CPU/RAM budgets; primary reassessment of uncertain findings is selective.
#Heading3 27.3 Source and evidence fingerprint structure [P]
A compatible evidence task fingerprint should consider source instance and stable object ID, exact revision/patch semantics, selected analysis unit, normalized context, supported language, prompt/model/validator versions and relevant methodology dependencies. A bare file path or timestamp is not sufficient. Fingerprint algorithm and invalidation policy must be approved in physical design to avoid stale reuse.
#Heading3 27.4 Primary AI contract verification [V]
Verify the actual model identifier (user-reported “Qwen3.8”), configured endpoint/API style, authentication, reported context length, streaming/nonstreaming format, structured-output capability, cancellation behavior, server-side request IDs, and measured concurrency/latency before freezing prompts. Reported 235K context is an input claim, not verified performance. Source material sent over HTTP requires approved internal transport protection or documented risk decision.
#Heading3 27.5 Fallback benchmark design [C/P]
Use representative GitLab changes for Java/Spring Boot, Angular, Kafka, Oracle, testing and security. Benchmarks should measure source-backed technical precision, attribution correctness, schema compliance, unsupported claims, inference latency, peak memory and impact on foreground responsiveness on a Core i5/16 GB Windows environment. [C] Select by measured benchmark; [O] candidate models, quantization, runtime and acceptance limits not preselected.
#Heading2 28. Scoring methodology and ECI formal specification (parameterized)
#Heading3 28.1 Proficiency contribution contract [C/P]
A competency scoring policy defines technology, version, indicator coverage, mandatory indicators, dimension weights, maximum credit per evidence type, quality corrections and sufficiency requirements. Scores are computed from validated attributed evidence; raw activity counts cannot override depth or quality.
A conceptual bounded aggregate may combine weighted normalized dimension contributions after eligibility. The actual formula, normalization ranges, caps, indicator coverage, technology-specific weights and calibration are open [O]; no sample numbers in the draft should be taken as production defaults. A method version must identify its exact rules, prompting and data applicability.
#Heading3 28.2 Sufficiency gate [C]
The gate must evaluate essential indicator coverage, implementation depth, attribution certainty, corroboration and quality. A single deep verified contribution can satisfy the gate where technology policy permits. “Insufficient Evidence” suppresses numeric proficiency even if an AI model guessed a number. Distinguish no observed activity, inaccessible source, pending validation and genuinely insufficient relevant evidence.
#Heading3 28.3 ECI calculation [C/P]
ECI combines configurable technology-specific weights for coverage, attribution, corroboration, recency and validation quality. Mandatory validation failures block publication, while deterministic confidence caps limit score overstatement under material uncertainty. Preserve dimension-level contributions and cap explanations. [O] weights, cap values, normalization and calibration require SME sampled pilot review.
#Heading3 28.4 Scope/method comparability [C]
No historical snapshots are recalculated. Comparisons crossing methodology versions must display a boundary marker. Evidence backfill is not counted as newly acquired capability; old evidence without recent activity does not automatically reduce proficiency. Project-limited observations must not silently become enterprise-wide scores.
#Heading3 28.5 Illustrative outcomes (NOT production weights)
| Engineering evidence situation | Expected logical outcome
| Complex, quality-tested implementation verified and attributable | May support high depth; exact proficiency dependent on full indicators
| Many identical trivial formatting commits | Low/zero useful contribution toward substantive indicators
| Security remediation tied to attributable MR, tests and Sonar issue | Specific remediation credit with corroboration
| Non-author code reviewer identifies and resolves a real design concern | Review competency credit, not automatic implementation ownership
| Historical deep evidence, no recent work | Retain demonstrated proficiency, reflect currency in ECI
| Model claims nonexistent source file | Quarantine; no score contribution
| Historical repo newly included | Reaggregate affected current competence; label backfill
#Heading2 29. Angular information architecture — detailed behavior specification
| Screen | Required data and components | State/action guards
| Management Overview | assessment freshness, coverage, technology gaps, ECI distribution, pending jobs | Only authorized management session; respect incomplete run labels
| Developer Profile | competency tree, 0–10 proficiency, 0–100 ECI, sufficiency, last observation, role target | Missing score rendered as status; no default 0
| Progression | historic snapshot points, current projection, method markers, backfill markers | Evidentiary drill-down tied to actual stored source IDs
| Evidence Explorer | MR/commit/review/quality references, contribution type, validation, attribution | Respect source availability and raw-code restrictions
| Team/Project Matrix | heatmaps, gap/coverage filters, confidence qualifiers | Clear scope coverage; prevent ambiguous averages
| Scope Profile Editor | fixed/dynamic selectors, exclusions, date ranges, version diff | Editing creates version; frozen run scope not edited
| Assessment Queue | job stage, time, progress events, retry/fallback, cancel/reprioritize | Actions RBAC gated; shared work preserved on cancellation
| Methodology Studio | dimensions, weights, indicators, sufficiency, ECI caps, version status | Draft/validate/approve/activate roles separated as configured
| Integrations & AI | service connection status, Qwen breaker, fallback, concurrency and health | Mask secrets, auditable configuration
| Reports | field whitelist, masking, preview, Excel/PDF requests, report history | Export requires independent permission, result status labels
| Security/Audit | users, roles, sessions, access/export/configuration audit | Restricted admin/auditor privilege
| Pilot Review | sampled findings, source evidence, score explanation, attribution correctness | Validation records retained; human ratings optional
[P] Use design-system components and reusable tables, charting and search filters. User accessibility, keyboard navigation, mobile behavior and visualization design details require UX review; a visually attractive dashboard must not replace traceable source evidence.
#Heading2 30. Security design and privacy threat cases
| Threat or failure mode | Preventive/Detective controls (proposed where implementation-specific) | Test reference
| Unauthorized access to individual assessments | Application-managed authentication, server-side RBAC, session expiry, explicit management membership | AT-17
| Unauthorized export | Separate export permission, whitelisted fields, server-side masking and audit | AT-17, AT-18
| Stored GitLab/Sonar/Qwen credentials exposed | Secret reference/encryption, restricted admin routes, log redaction and rotation procedures | Security test candidate
| Prompt injection in code comments/README | Treat code as data, fixed instruction boundary, output schema and source-backed validator | AT-08
| Fabricated or contradictory AI evidence | Exact source/revision verification, deterministic checks, quarantine | AT-08
| Cross-developer attribution leakage | Stable identity, verified aliases, contributor-specific evidence and review attribution | AT-01
| SQL/HTML injection | Parameterized data access, request validation and Angular contextual escaping | Security test candidate
| CSRF/session replay | Appropriate session/token pattern, CSRF protection where cookies used, session revocation | Security test candidate
| Secrets/source code in exports or logs | Whitelist export fields, no code by default, inference logging controls, classification labels | AT-18
| Unauthorized methodology activation | Config/approval permissions, version checks, immutable change audit | AT-13
| Stale shared task lease or duplicate API calls | Oracle transaction ownership, expiring leases, idempotent task identity | AT-06, AT-07
| Unencrypted source snippets over internal HTTP | Internal TLS/mTLS proxy or explicitly approved risk/network design | Security review
| Employee assessment data retained indefinitely | Authorized retention policy, least privilege, backup governance, legal exceptions | AT-21
[C] Indefinite retention applies to persistent operational/derived records, but does not authorize keeping permanent source-code checkouts. [O] Exact authentication mechanism, encryption keys, password policy, session limits and transport controls require security design confirmation.
#Heading2 31. Capacity, operability and failure-handling plan
#Heading3 31.1 Windows resource budgeting [C/P]
Mandatory capability: run local fallback without GPU on Core i5/16 GB RAM while Angular/Spring Boot remain usable. Recommended benchmark should measure process RSS/heap, local model peak memory, thread count, time per evidence unit, GitLab/Sonar network/DB load, and foreground UI response. Initial CPU worker concurrency is an implementation hypothesis, not a confirmed setting.
#Heading3 31.2 OpenShift resource planning [C/P]
Same Spring Boot API and assessment logic with CPU-only model worker; proposed separate API/worker pods to control CPU/RAM contention. Exact requests/limits, replicas, volumes, egress rules, secret mounts and health endpoints remain [O]. Scheduling availability remains best effort; tasks and evidence must remain recoverable after worker failure.
#Heading3 31.3 Oracle growth model [C/P]
Persistent audit, events, findings and snapshots are indefinite. Estimate row growth from (developers × repositories × source changes × observations × tasks × retained event volume) using real pilot ingestion rates rather than assumed per-day constants. Plan indexing, statistics, backup, monitoring and archive-friendly storage architecture while observing no automatic data-age deletion.
#Heading3 31.4 Minimum operational metrics
Queue depth and oldest task, source synchronization lag by connector, worker lease conflicts, Qwen concurrent requests and circuit-breaker state, inference error and fallback ratio, CPU/RAM pressure, source/evidence validation rejection rate, insufficient-evidence rate, per-run progress, snapshot finalize success, export activity and Oracle growth. Exact alert thresholds remain [O].
#Heading2 32. Functional test design and coverage details
The PRD AT-01–AT-22 and earlier FAT-01–FAT-25 form the acceptance catalog. Proposed lower-level tests include:
| Test case | Input/condition | Expected evidence of correctness
| T-INT-01 | Same GitLab user across 4 repos | One canonical developer with four source scopes
| T-INT-02 | GitLab 403 on one project | Source access warning; no conclusion of zero contribution
| T-INT-03 | MR updated after previous cursor | Late review/patch discovered; affected task refreshed
| T-DLT-01 | Missed Tuesday schedule | Wednesday source delta includes intervening changes
| T-DLT-02 | Force-push changes SHA | Source version supersession, compatible evidence invalidation
| T-DED-01 | Two runs request same inference fingerprint | One shared task, two subscribers, independent publications
| T-DED-02 | One subscriber cancels | Other subscriber retains task and successful result
| T-AI-01 | Qwen unavailable repeatedly | Circuit breaker, no request storm, eligible fallback
| T-AI-02 | Qwen timeout ambiguous | Bounded attempts and task idempotency, no duplicate accepted finding
| T-AI-03 | Fallback low confidence | Selective primary reassessment queue when Qwen healthy
| T-AI-04 | Model invents evidence source | Rejected/quarantined, never reaches proficiency engine
| T-ATT-01 | Reviewer-only contribution | Review credit; no automatic implementation credit
| T-SCR-01 | Minimal evidence | Null numeric proficiency and explicit insufficiency
| T-SCR-02 | One deep independently verified contribution | Sufficiency may pass according to versioned technology rule
| T-ECI-01 | Missing attribution corroboration | Configured cap applied with explainable reason
| T-HIS-01 | Existing snapshot and backfill | Prior snapshot unchanged; current advisory updated with backfill code
| T-HIS-02 | New methodology version | Prior snapshot unchanged, current method identifiable, comparison warning
| T-GOV-01 | Human rating absent | Automated advisory fully functional
| T-UI-01 | SSE disconnect | REST polling/event replay restores accurate job state
| T-SEC-01 | View-only user calls export endpoint | Server rejects and writes denied action audit
| T-EXP-01 | Export with masking | Permitted masked fields and source-code exclusion verified
| T-OPS-01 | Windows CPU memory pressure | Adaptive pause/throttle without data loss; UI responsive
Sample pilot sign-off requires documented review of selected scoring patterns, source interpretations and contributor attribution. No numerical accuracy tolerance or throughput target has yet been approved.
#Heading2 33. Requirements-driven implementation planning inputs
The following is a dependency-aware candidate backlog [P], not authorization to implement.
| Work package | Deliverables for approved implementation phase | Prerequisite
| WP-01 Architecture/contracts | Component interfaces, final dependency versions, deployment mode choices, confirmed Qwen/GitLab/Sonar endpoints | PRD/DRD approval and source access
| WP-02 Oracle logical/physical design | Entity relationships, transactional invariants, migration scripts after coding authorization, sizing and privileges | WP-01, DBA review
| WP-03 Security/application foundation | Authentication/RBAC, protected config, audit event contracts, Angular shell | WP-01–02
| WP-04 Source identity/evidence connector | GitLab/Sonar acquisition, canonical identities, source catalog and cursor logic | WP-02–03, verified source API
| WP-05 Task registry/orchestration | DAG, shared leases/subscribers, scheduler and job controls, SSE status | WP-02–04
| WP-06 Primary AI/evidence validation | Qwen adapter, prompts/response schema, validation/quarantine and attribution | WP-04–05, Qwen contract
| WP-07 CPU fallback/resource controls | Benchmark, model packaging, adaptive scheduling, selective reassessment | WP-05–06, Windows performance tests
| WP-08 Skills methodology/scoring | Taxonomy, versioning, rule engine, sufficiency, proficiency and ECI | WP-02, WP-06
| WP-09 Snapshot/progression/reporting | Controlled publication, immutable snapshots, evidence links, heatmaps, role gaps, Excel/PDF | WP-08
| WP-10 Pilot and functional acceptance | Representative project pilot, sampled verification, integration tests and sign-off | WP-01–09
The detailed implementation plan should estimate each work package only after validating source APIs, model throughput and Windows resource measurements. Resource/cost/date estimates cannot be defended from the discovery conversation alone.
#Heading3 33.1 Definition of ready for coding
Product and detailed design approved separately from code authorization.
Verified API contracts of GitLab, SonarQube and primary Qwen are available or explicitly risk-managed.
Oracle schema naming/security strategy and deployment targets confirmed.
Initial technology list and pilot sample selected, with provisional scoring and ECI parameters visibly labeled.
Benchmark method and acceptable fallback quality/resource behavior agreed.
Individual work packages, test acceptance and owner sign-offs established.
Separate explicit user approval given for application code, SQL DDL and scaffolding.
#Heading2 34. Open-parameter resolution matrix — design to implementation
| Parameter | Status | Recommended method of finalization
| Qwen3.8 actual model, tokens, HTTP contract and auth | [V] | Inspect on-prem inference server and execute benign contract test
| Qwen transport protection, request IDs and timeout semantics | [O] | Security and integration design review
| GitLab edition/version, supported endpoints and pagination/rate limits | [V] | Query installed GitLab server API documentation/capabilities
| SonarQube edition/version, measures/issue API semantics | [V] | Verify installed SonarQube Web API and project mapping
| CPU model candidates, quantization, runtime, minimum accuracy | [O] | Run benchmark on actual Windows 16 GB hardware
| Competency catalog and indicators by technology | [O] | SME taxonomy workshop and representative pilot
| Scoring weights and sufficiency indicators/thresholds | [O] | Methodology design, pilot sampling and approval
| ECI weights, confidence caps and recency curves | [O] | SME pilot calibration and methodology version approval
| Oracle physical tables, indexes, transaction/lease design | [O] | DBA physical design and performance validation
| UI/API performance targets, resource maxes and concurrency | [O] | Measured baseline and target approval
| Sensitive data classification, indefinite retention legal exceptions | [V] | Organizational policy/legal/security review
| Export field matrix, masking policies and report binary retention | [O] | Management/security governance workshop
| Production pilot composition and methodology approval authority | [O] | Project owner and SME sign-off
| Assessment provisional/full publication completeness policy | [O] | Operational product acceptance
End of combined detailed requirements and design supplement. No application code or Oracle DDL produced.
#Heading2 35. v2 architecture review resolution and precedence
This section incorporates the complete external review and internal technical assessment. [C] Q1–Q75 approved; [R2] recommended change requiring approval; [V] verify in target environment; [O] parameter/policy unresolved. The Q1–Q75 record remains the approved architecture baseline, including Q70 indefinite persistent record retention, Q74 functional acceptance, Q37/Q68 CPU fallback, and support for Windows/x86/OpenShift. Proposed changes below do not silently override those decisions.
| CR | Technical fault/risk | Proposed technical response | Requirement references | State
| 01 | AI throughput cannot be inferred from nominal context/concurrency | P0 measured MR-level throughput and eligibility filter; weighted latency model | F009–F018, F044, F051 | R2/V
| 02 | Small CPU model cannot defend complex semantic conclusions | Qualify triage only by default; semantic claims require independently passed benchmark | F019–F020 | R2; approval needed
| 03 | Reference-valid hallucinations | Typed claim validators + gold-labelled sampled review and precision targets | F017, F023–F026, F058 | R2
| 04 | Lossy Git identity/diff transformations | Git API plus conditional partial/shallow checkout, patch lineage, attribution confidence | F002, F010, F021, F052–F053 | R2
| 05 | Sonar issue author and branch capability misinterpreted | Capability matrix and project/MR evidence separation | F010, F021, F060 | R2/V
| 06 | Scores have no stable meaning; AI-code detector ungrounded | 0–10 anchors and tech-specific indicators; detectable artifact exclusions only | F022, F024, F057 | R2
| 07 | Model outputs wrongly coupled to methodology and taxonomy | Independent source/observation/mapping/scoring/snapshot entities and fingerprints | F014, F041–F042, F054, F061 | R2
| 08 | Ambiguous current score and provisional forever | Org canonical view and separate run/publication/coverage status dimensions | F029–F031, F055–F056 | R2
| 09 | Mixed deployment queues, unknown Qwen model, plaintext source transfer | One active execution domain per schema, verify API model, TLS or approved secure proxy | F018, F045, F062 | R2/V
| 10 | Unbounded operational event storage; personal-data retention risk | Capacity partitioning, legal/HR review, proposed event compaction if approved | F038, F043 | R2; Q70 conflict
| 11 | Evaluation biased toward visible code | Applicability, coverage, flags, limited-use policy and correction channel | F021, F034–F035, F046, F059 | R2
| 12 | All modules mandatory on day one | P0/P1 vertical slice, later full feature rollout | F001–F050 | R2
#Heading2 36. Revised logical reference architecture [R2]
Management Angular SPA (RBAC, scoped/canonical views, ECI, reports)       | REST + SSE / polling with replaySpring Boot modular monolith: command API | read model | security | export       | transactional outbox & Oracle checkpoint/queueGitLab API ---- Git object retrieval adapter ---- temporary secured source cacheSonarQube API -- capability negotiation ------ evidence collector       | identity resolution, diff completeness, content lineage       vDeterministic extraction/filtering (technology detectors, AST, tests, config)       | eligible semantic change-set queue       vQwen inference adapter (global 2 slots; bounded retry/circuit breaker)       |  CPU model: triage-only by default [proposed; pending approval]       vTyped technical observation registry + claim-specific validators       vCompetency mapping (taxonomy version) --> scoring/sufficiency/ECI (method version)       vCanonical current profile | scope-limited projection | immutable snapshot       vAudit, evidence drill-down, guarded Excel/PDF export, management intelligence
Dependency boundary invariant: A source fingerprint must not contain scoring weights; an AI observation fingerprint must not contain taxonomy mapping or scoring weights unless the prompt genuinely used those inputs. If a model prompt depends on a competency vocabulary, tag it explicitly as taxonomy-dependent and invalidate only those observations affected by a taxonomy change. Prefer extraction that reports neutral technical facts in a controlled observation ontology, then map observations to taxonomy separately.
Functional degradation: GitLab/Sonar collection and deterministic extraction continue when Qwen is unavailable. Semantic tasks remain waiting with durable cursor and reason. A partial assessment is never represented as fully assessed. Source-code material is minimized and not persisted in an unrestricted prompt log.
#Heading2 37. P0 capacity and inference economics [R2/V]
#Heading3 37.1 Baseline quantities and assumptions
User-supplied scenario: <20,000 historical GitLab MRs, 100+ active engineers across selected projects. These counts are not evidence of current daily rate, distribution by MR size or distinct developer contributions. A prior 120,000-MR critique used illustrative developer × MR/month × months assumptions and must not replace real source enumeration. Distinguish unique MR/change set from developer attribution link: one MR may represent several engineers.
For MRs indexed by complexity bucket b: AI_requests = Σ_b MRs_b × eligible_share_b × mean_calls_b + separate_rollup_requests. Elapsed_Qwen = Σ_b(requests_b × latency_b) / (2 × effective_capacity_fraction), plus retries, outages, cache misses and queue wait. Account for P50/P95 latency and tokens in/out separately; long prompts may cause nonlinear latency and truncation. A lower bound is not a forecast without a measured prompt distribution.
| Illustrative 20k-MR model | AI eligibility | Mean prompts/eligible MR | Request latency | Effective utilization | Qwen-only elapsed
| Every MR once | 100% | 1 | 30 sec | 70% | 4.96 days
| Moderate filtering | 50% | 1.5 | 30 sec | 70% | 3.72 days
| Strong filtering | 25% | 1.5 | 30 sec | 70% | 1.86 days
| Selective AI | 10% | 1.5 | 30 sec | 70% | 0.74 days
Not included: Git API or temporary clone collection, static parsing, developer/MR roll-ups, Oracle persistence, checkpoints, retries, validation, limited shared capacity, manual sample adjudication or deployment stabilization.
#Heading3 37.2 Mandatory P0 benchmark design (recommended, requires P0 approval)
Enumerate unique MRs and changed files/lines, split by repository/technology, size, age, author count and test/code/config categories; account for direct commits lacking an MR.
Build a stratified sample with small, medium, large, complex, security-sensitive and generated-only cases. Store sample fingerprints and authorized access paths, not an uncontrolled source archive.
Record deterministic exclusion rate and false-negative analysis; explicitly include rare but high-impact changes that bypass filters.
Measure Qwen request/response token counts, processing latency P50/P90/P95, timeout/retry rate, output validity, infrastructure sharing and global concurrency enforcement.
Compare single MR semantic pass, hierarchical split of large MRs, cheap deterministic extraction and optional technology-aware batching while preserving contributor attribution.
Project baseline duration at optimistic/median/adverse conditions; estimate continuous daily backlog stability under real incoming rate and allowed operating hours.
Report whether all-history full semantic coverage is feasible; if sampling is proposed, show a separate coverage_fraction, sampled repository/date strata and limitations on any claimed org-wide result.
Recommended go/no-go criteria: measured baseline completion projection fits an approved window; API and storage support chosen retrieval; representative validated observations have acceptable accuracy. Exact thresholds require product and architecture signoff.
#Heading2 38. Source completeness, Git lineage and attribution contract [R2]
#Heading3 38.1 Retrieval strategy
Query GitLab metadata APIs for MR identity, lifecycle, contributors, commits, reviews, approvals, discussions, pipelines, branches and changed-file list, with pagination and rate limits.
Mark diff_completeness=COMPLETE|TRUNCATED|UNKNOWN. For large diff limitations, securely retrieve only necessary git objects using a shallow/partial fetch when permitted; preserve remote canonical project and revision identities.
Store normalized source object identifiers, base/head/object commit IDs, normalized patch identity, path renames and content fingerprints; avoid attributing renamed or reformatted mass changes as substantive authorship.
Temporary local source retrieval is allowable under the approved controlled-cache requirement, followed by best-effort secure cleanup and cleanup audit. Never promise complete erasure from underlying storage without verifying the platform’s capabilities.
A merge request is the default semantic envelope, not the exclusive evidence unit. Preserve direct commits, code review, merged patches, tests and refactor histories with their own source identities.
#Heading3 38.2 Contributor attribution model
| Attribution signal | Positive use | Uncertainty / rejection condition
| Verified GitLab user ID | MR ownership, review and actions | Account alias and merge/squash distinctions
| Commit metadata and co-author trailers | Possible implementation/coauthor evidence | Unverified email, authored-by bot, forged trailers
| MR diff versus original commit lineage | Attribution across squash/rebase | Unrecoverable original commits
| Patch-equivalence and cherry-pick relationship | Duplicate detection | Genuine independent redesign must not be collapsed
| GitLab discussion/reviews | Review, debugging and design contributions | Approval-only review is not proof of deep technical review
| Git blame/line last-touch | Weak corroboration only | Not proof of introducing a defect
| Identity resolution mapping | Authorized verified alias consolidation | Unknown identity stays unresolved; no guessed match
Every contribution link records actor_identity, role, attribution_basis, confidence, reviewed_by, ambiguity_reason, source_span, and duplicate-link controls. Pair programming without reliable attribution remains unknown or shared-provenance evidence; do not assign equal implementation proficiency by assumption.
#Heading2 39. Capability-adaptive SonarQube integration [R2/V]
Discover and persist server edition, version, enabled APIs, project/branch/PR availability, issue history and accessible quality data in a versioned capability record. Use project-level static analysis, rules, security and coverage as contextual evidence. Attribute MR-specific changes only when a verifiable branch/PR relationship is supported; no developer-specific coverage unless directly supported by actual granular source data and a defensible attribution rule. Issue creator/last-touch author cannot be treated as the engineer who originally introduced or remediated the issue. For unavailable or ambiguous dimensions record NOT_SUPPORTED or UNATTRIBUTED, never zero quality or inferred score.
#Heading2 40. Typed technical observations and claim-specific validation [R2]
#Heading3 40.1 Five-layer persistence / version model
| Layer | Proposed logical entities | Version/fingerprint input | Recompute trigger
| Source | SOURCE_OBJECT, CODE_CHANGESET, SOURCE_REVISION, CONTRIBUTION_LINK | repository, revision, normalized content hash | actual change, identity correction
| Observation | TECHNICAL_OBSERVATION, CLAIM_VALIDATION, AI_MODEL_EXECUTION | evidence hash, extractor, model, prompt and validator versions | invalidated evidence, extractor/model/validator change where necessary
| Mapping | OBSERVATION_COMPETENCY_MAP | observation ID, taxonomy and mapping-rule versions | taxonomy/mapping update
| Scoring | COMPETENCY_CONTRIBUTION, SUFFICIENCY_RESULT, ECI_RESULT | observations/mapping IDs, scoring/ECI-method version | scoring/ECI/role-policy update
| Publication | CURRENT_PROFILE_PROJECTION, SCOPED_ASSESSMENT, IMMUTABLE_SNAPSHOT | scope universe, run, method, evaluation watermark | eligible new evidence or approved method activation
A full historic source-code copy is not an immutable evidence requirement; retain protected derived findings and source references with authorized on-demand retrieval.
#Heading3 40.2 Observation JSON-like conceptual contract (not executable code)
Fields: observation_id, source_identity, source_revision, change_set_id, contributor_links[], technical_claim_type, subject_artifact, evidence_spans[], deterministic_facts[], semantic_explanation, counter_evidence[], validation_type, validation_status, reason_codes[], extractor_version, model_id, prompt_version, validator_version, input_content_fingerprint, inference_time, observed_confidence, provenance. Do not embed a mandatory skill_id or scoring_weight in the canonical observation. Mapping to skills is independently versioned.
#Heading3 40.3 Claim validation pattern examples
| Claim | Independent check candidates | Limitations and required handling
| Kafka idempotent producer | Effective producer configuration/default under dependency version, transactional and producer API calls | enable.idempotence alone does not prove end-to-end processing idempotency
| Kafka consumer duplicate safety | Application dedup key/store, transaction boundary, offset commit sequencing, failure-handling tests | Static evidence may be insufficient to prove runtime exactly-once properties
| Correct Spring transaction use | @Transactional invocation boundary, propagation, DB update and error flows | Proxy bypass/self-invocation, cross-service actions must be evaluated
| Hibernate N+1 mitigation | Query method, fetch graph/join batch and performance/test evidence | Presence of join fetch alone does not prove fix on all paths
| Oracle performance tuning | Query/index/execution plan comparison and test/run data if present | Diff alone rarely proves latency improvement
| Authorization implementation | Route/access rule, server-side authorization checks, negative permission tests | Frontend-only restrictions are not sufficient
| Angular lazy route | Router/module and dynamic load path | Lazy import must actually be reachable from route config
Allowed outcomes: VERIFIED, PARTIALLY_SUPPORTED, CONTRADICTED, UNVERIFIABLE, QUARANTINED. Only admissible, sufficiently corroborated assertions can contribute to claims whose methodology requires verified evidence. Structural schema and source-reference validation are necessary but not sufficient. Automated claim checks have explicit limits and must not be described as proof of arbitrary semantic truth.
#Heading3 40.4 Source/claim immutability invariant
When a claim is invalidated, append a new validation outcome and update current projections, not the historical source object or published old snapshot. Methodology-only weight change must generate zero Qwen requests unless an independently documented semantic extraction requirement is newly introduced.
#Heading2 41. Proficiency, sufficiency, ECI and pilot calibration specification [R2]
#Heading3 41.1 Rating anchors and competency-specific mapping
Base level interpretations: 0 = no demonstrated capability under sufficient applicable evidence; 1–2 introductory/basic; 3–4 foundational/developing; 5–6 independent/proficient; 7–8 highly proficient/advanced; 9–10 domain-level technical authority. INSUFFICIENT_EVIDENCE, NOT_APPLICABLE, NOT_EVALUATED and PROVISIONAL must be distinct statuses and must not become zero. Each technology/competency rubric has anchored observable behavior, negative evidence, depth/breadth evidence dimensions, role applicability and approved level interpretations. Expertise is evidence-based and does not require formal managerial rank.
| Example technology | Sample 5–6 indicators | Sample 7–8 indicators | Potential 9–10 indicators (must be corroborated)
| Kafka | Correct producer/consumer, schema, retries, commit controls | Proven duplicate resistance, rebalancing recovery, ordering/throughput tuning | Reusable resilient high-throughput messaging architecture and complex incident remediation
| Spring Boot | Correct API/service/transaction design, validations, tests | Security, resilience, distributed transaction tradeoffs, observability | Cross-service architecture standards, systemic scaling/debugging innovations
| Oracle SQL | Queries, joins, transaction logic and basic indexes | Execution plan tuning, lock/concurrency handling, tuning with evidence | Deep systemic data/transaction performance redesign supported by measured outcomes
| Angular | Component boundaries, RxJS, services and test patterns | State/performance/accessibility/security optimization | Advanced reusable frontend architecture and demonstrated systemic optimizations
| Hibernate | Mapping, fetch behavior, session and unit-of-work practices | Optimized fetch, N+1 remediation, transactions and concurrency | Complex ORM/data-layer performance or consistency designs
| IBM MQ | Correct put/get, correlation and recoverability | Transactions, redelivery, idempotent processing and performance tuning | Deep end-to-end secure/resilient messaging architecture
Sample examples are not production criteria until approved by technology SMEs. Do not auto-award level 10 based on one isolated change.
#Heading3 41.2 Sufficiency and scoring steps
Determine applicability of competency and authorized evidence scope.
Resolve identity and attribution (uncertain contribution cannot receive confirmed individual credit).
Select corroborated eligible observations by type, complexity and source lineage; de-duplicate derivative signals from the same underlying work.
Apply approved technology-specific mandatory indicators, depth, coverage, corroboration and quality thresholds. Permit one exceptional substantive contribution if the approved technology rule explicitly allows it.
If insufficient, emit nullable score and evidence coverage/recency/ECI explanations.
If sufficient, compute criteria-level contributions, bounded 0–10 proficiency and separate ECI with configurable deterministic caps and traceable reason codes.
Keep optional official/human/self assessments in independent records. Never treat advisory result as HR determination.
Illustrative only: weights and ECI caps remain unresolved; no final formula is approved. Score rules depend on methodology version, whereas source observations do not depend on weights. Role-target updates affect gap views, not proficiency history.
#Heading3 41.3 Calibration metrics and adjudication
Construct a representative labelled sample across technologies and MR complexities, positive/negative claims, contributor ambiguity and poor-quality changes. A proposed governance arrangement uses two independent SMEs with adjudication of disagreements. Measure claim precision and recall, contributor attribution accuracy, skill mapping precision, structured reference validity, false accepted hallucinations, and score error relative to reviewer anchor. Proposed pilot targets: ≥95% claim precision; ≥98% attribution accuracy on adjudicated comparable cases; ≥90% mapping accuracy; no fabricated references accepted; ≥85% of scored cases within ±1 level of SME reference. These targets are not approved Q74 functional gates yet; report sample counts and uncertainty bounds alongside every percentage. Avoid measuring against historically subjective human ratings as ground truth without reconciliation.
#Heading2 42. Canonical profile projection and terminalization states [R2]
#Heading3 42.1 Profile selection and update
A CANONICAL_PROFILE_CONFIG identifies the approved organizational repository universe, timeframe/coverage policy, active scoring and mapping versions and refresh method. The default management skills view reads only its latest successfully published CANONICAL_CURRENT_PROFILE with source coverage and update watermark. A targeted/scoped run may share validated evidence but writes a distinct SCOPED_RESULT and may affect canonical current only through eligibility-aware projection updating. Display the scope banner on every drilled view; no last-write-wins by whichever run finished most recently.
#Heading3 42.2 Orthogonal states
| Dimension | Values | Invariant
| Execution | QUEUED, RUNNING, WAITING_EXTERNAL, SUCCEEDED, SUCCEEDED_WITH_LIMITATIONS, FAILED, CANCELLED | All queue tasks have terminal or explicitly deferred reason before finalization
| Publication | UNPUBLISHED, PARTIALLY_PUBLISHED, FINALIZED | Partial result may be shown only with banner and completeness metrics
| Evidence | VERIFIED, PARTIAL, INSUFFICIENT, UNVERIFIABLE, NOT_APPLICABLE | Never claim complete evidence from unsupported sources
| Rating | ADVISORY, OFFICIAL_PENDING, OFFICIAL_APPROVED, OFFICIAL_REJECTED | Human approval mandatory for official rating if enabled
Proposed terminalization criterion: a run may be finalized when all required tasks have accepted terminal outcomes, or after an approved cutoff where unresolved tasks are persisted as DEFERRED_WITH_REASON and run status becomes SUCCEEDED_WITH_LIMITATIONS; publication must disclose source coverage, unfinished inference count, unresolved identity and delayed evidence. New work later produces a new current projection/snapshot, never a mutation of previously finalized history. Cutoff, mandatory task classes and validity requirements are [O].
#Heading2 43. CPU fallback, model capabilities and trust boundaries [C/R2/V]
Confirmed: Qwen is primary and globally limited to 2 concurrent requests, using retries, breaker and durable checkpoints; local CPU fallback exists, selected through benchmarks; eligible fallback findings may be selectively reassessed after primary recovery. Proposed revised restriction: fallback initially performs triage/classification/boilerplate detection and non-authoritative summaries; it does not emit accepted high-complexity competency claims unless a documented claim-specific pilot verifies that competency type. This narrows prior intent and requires formal CR-02 approval.
Verification checklist: call actual model endpoint and obtain engine/model version, context/window effective input limit, tokenizer/input format, max output tokens, timeouts, HTTP transport and supported idempotency/request IDs, global slot ownership across multiple workers, token/sec under concurrent load and outage behavior. “Qwen3.8” and “235K context” are reported configuration labels, not verified published model facts. Do not infer model ID from a similarly named public checkpoint.
Production transport [R2]: TLS termination directly or via approved secure internal reverse proxy, authenticated service identity, authorized hosts, no secret prompt logging, source minimization and controlled egress. If an endpoint can serve only plaintext, raise explicit security decision and remediation rather than silently treating plain HTTP as acceptable.
#Heading2 44. Deployment isolation, Oracle operations and storage [C/R2]
Proposed execution-domain rule: one active deployment domain per Oracle schema, with multi-pod worker concurrency coordinated by atomic Oracle acquisition (SKIP LOCKED or equivalent row-based lease) and global Qwen slot table. Windows and x86 desktop compatibility remain required as Q1–Q75 scope; the primary production target (OpenShift versus Windows/Linux) remains a release architecture approval item. Separate environment-specific schemas, credentials, event streams and queues; do not allow a development workstation to unintentionally dispatch against production.
Storage dimensions: unique source events × derivations × observation claims × mapping versions × run participation × job attempts × audit events. Measure and index each separately. The Q70 baseline remains indefinite persistent assessment and operational retention. A proposed tiered policy would compact high-volume progress/task attempt noise but only after legal/HR/security and product approval. Until such approval, no automatic age-based deletion of persistent records. Source checkout cache follows explicitly temporary retention.
#Heading2 45. Employee assessment limitations and dispute handling [R2]
Capture ROLE_APPLICABILITY, SOURCE_COVERAGE, OBSERVABILITY_LIMIT, IDENTITY_AMBIGUITY and EVIDENCE_AGE separate from actual proficiency. Rules must not reward MR volume and must not penalize architects, leads, reviewers, incident responders or excluded-repository contributors merely for missing coding activity. Review participation and bug fixes contribute to distinct competency types; performance and management dimensions outside integrated evidence remain unassessed. A proposed management/HR-facilitated correction channel records issues and verified evidence amendments while preserving historical snapshots and audits. No developer assessment dashboard is added without reversing the management-only confirmed decision. Use an explicit disclaimer and avoid solely automated adverse employment decisions.
#Heading2 46. Updated interface and data contract additions [R2]
| Resource/action (conceptual) | Purpose | Required fields or safeguards
| GET /capabilities | API/source/model readiness | source edition/version, enabled features and verification timestamp, no secret values
| GET /assessments/capacity | P0 benchmark views | MR buckets, filter fraction, latency distribution, assumptions, forecast
| GET /developers/{id}/canonical-profile | Default org-wide current view | canonical config/version, coverage, methodology, watermark, score/ECI
| GET /assessments/{id}/scope-profile | Scope-specific result | frozen scope and comparison limitation banner
| GET /observations/{id} | Technical claim evidence | source ref, claim type, validator state, counterevidence, provenance
| POST /observations/{id}/review | Authorized sampled adjudication | independent reviewer, disposition and supporting evidence; audited
| GET /runs/{id}/completion | Orthogonal status/completeness | execution/publication/evidence state, outstanding tasks and deferred reason
| GET /taxonomy/{version}/rubrics | Anchored proficiency definitions | competency indicators, level rubric, applicability, review/approval status
| POST /methodologies/{id}/validate | Calibration before activation | dataset version, precision/recall/attribution/score error and SME outcomes
| GET /sources/{id}/diff-completeness | API/clone integrity signal | COMPLETE/TRUNCATED/UNKNOWN, authorized retrieval path
| POST /assessment-corrections | Proposed manager-mediated correction | permission, reason, evidence reference, review state and immutable history
This is a contract inventory, not application code or OpenAPI implementation. Existing v1 endpoint semantics should be extended without breaking stable client contracts; use formal API versioning if response semantics change materially. AuthN/RBAC is server-side for every endpoint; source code is excluded by default from all exported or logged objects.
#Heading3 46.1 Data-model invariants and transaction design
Source identity is independent of human attribution; a contributor-to-MR mapping may have multiple provenance records and confidence states.
OBSERVATION is immutable per source/extractor/model/prompt/validator version; when superseded, append a new observation revision and link it to the predecessor.
MAPPING links observation to approved taxonomy version; SCORING links mapped evidence to methodology version; SNAPSHOT stores the exact projection basis and coverage watermark.
State changes are transactional with an outbox entry for live progress; SSE replay must reconstruct current state after retention or reconnect policy is applied.
Database job leases expire safely; re-dispatching after crash must not publish duplicate scoring or consume Qwen slots in excess of two. Timeout ambiguity after external inference must be handled through result IDs where supported or idempotent accept logic.
Distinct source collection watermark, semantic analysis watermark and published canonical watermark; never advance a watermark on failed or partial ingestion as though it were complete.
#Heading2 47. Expanded P0 verification and test matrix [R2]
| Test ID | Scenario | Expected outcome
| V2-T01 | 20k historical MRs with measured size strata | Capacity projection with distribution/assumptions and confidence bounds
| V2-T02 | One MR squash merge with multiple authors | Credited only to verified attributable contributors, ambiguities disclosed
| V2-T03 | Rebase/cherry-pick same content | Evidence deduplicated without losing valid independent contribution
| V2-T04 | Missing developer email mapping | UNRESOLVED_IDENTITY, no speculative credit
| V2-T05 | Very large API-truncated diff | Partial/shallow clone fallback or explicit incomplete coverage
| V2-T06 | Format-only rename | No inflated coding proficiency
| V2-T07 | Sonar edition has no MR analysis | MR-specific metrics unavailable; project-level context retained
| V2-T08 | AI cites real lines but false Kafka idempotence claim | Contradicted/unverifiable claim not admitted as verified technical evidence
| V2-T09 | Weight-only methodology change | No re-inference; recompute affected current scores; old snapshots intact
| V2-T10 | New taxonomy competency derivable from old facts | Remap existing observation without re-inference
| V2-T11 | New competency needs missing facts | Controlled targeted extraction, not automatic full-history replay
| V2-T12 | Partial Qwen outage after deterministic collection | Queue resumes from checkpoint; coverage and waiting state visible
| V2-T13 | Cutoff with pending semantic tasks | Terminal state SUCCEEDED_WITH_LIMITATIONS, no misleading completeness
| V2-T14 | Scoped individual run completes after org-wide run | Canonical current view not overwritten by out-of-scope result
| V2-T15 | Methodology pilot with labelled contradictory sample | Report precision/recall and independently adjudicated accuracy
| V2-T16 | Human title/role and excluded repository | NOT_APPLICABLE/coverage warning rather than default 0
| V2-T17 | AI-authorship guess on human-like source style | Style-only inference never changes credit; identifiable generated files excluded
| V2-T18 | Two environments accidentally point to same Oracle schema | Detect/reject unsupported concurrent execution-domain configuration
| V2-T19 | Qwen plaintext-only endpoint in production mode | Secure transport requirement flagged; fail closed absent explicit exception
| V2-T20 | Same task requested by two assessments then one cancelled | Shared task preserved for remaining run; no double Qwen slot
| V2-T21 | Changed code after snapshot finalized | New projection/snapshot; immutable old result preserved
| V2-T22 | Export detailed competency with raw code by default | Raw code absent; export audited and RBAC verified
| V2-T23 | Fallback model attempts unsupported semantic claim | Triage-only result cannot award skill under proposed CR-02 restriction
| V2-T24 | Unverified Qwen model context advertised at 235K | P0 records measured limit, chunks within verified capacity
Existing 25 functional acceptance tests remain in force; these are supplemental tests and proposed methodology gates. Requirement to run every test as a formal release gate is not implied by the previously selected Q74 Option A without separate approval.
#Heading2 48. Revised delivery sequence and agentic development controls [R2]
P0 feasibility → P1 single vertically integrated slice → P2 source processing, checkpoints, canonical projections → P3 management intelligence and governance → P4 remaining confirmed capabilities and multi-environment support. Product completeness remains all approved F001–F050 plus accepted v2 changes.
For AI-led implementation, allocate independent worktree/branch ownership by API/data contracts: ingestion; inference/validation; mapping/scoring; Oracle orchestration; Angular UX; security/testing. Automated agents may generate code and tests only after explicit authorization. Require an integration owner, API contract tests, ephemeral test data, independent review of AI scoring claims, database migration strategy and CI quality gates. No estimate is guaranteed solely because an agent can work continuously; correctness and real infrastructure access dominate the critical path.
#Heading2 49. Open-item and approval matrix
| Open ID | Approval/verification | Why blocking
| V2-D01 | Accept/defer CR-01–CR-12 individually | Prevents unapproved reversals of Q1–Q75
| V2-D02 | Verify Qwen engine, request schema, effective context, model ID, speed, concurrency and transport | Prompt size, queue throughput, security
| V2-D03 | Benchmark 20k MR distribution, filters, prompts and latency | Baseline feasibility and P0 estimate
| V2-D04 | Approve proficiency levels and technology-specific semantic rubrics | Score interpretability
| V2-D05 | Approve sample size, independent SME adjudication and target quality metrics | Pilot validity
| V2-D06 | Decide fallback claim authority (triage-only or broader) | Compliance with original fallback requirement
| V2-D07 | Confirm GitLab/SonarQube versions, edition, APIs, partial clone permission | Attribution completeness
| V2-D08 | Define canonical org-wide evidence scope and profile eligibility | Management default view
| V2-D09 | Set terminalization deadline and minimum required task closure | End-state and partial publication
| V2-D10 | Confirm production secure Qwen transport and secret storage | Source confidentiality
| V2-D11 | Agree one execution domain per schema and primary environment | Deployment and queue ownership
| V2-D12 | HR/legal approval of any amendment to Q70 indefinite retention | Privacy and Oracle growth
| V2-D13 | Formal role bias, correction/review and limited employment-use policy | Employee assessment fairness
| V2-D14 | Final scoring, ECI caps, evidence sufficiency and role target parameters | Reproducibility
| V2-D15 | Approval of phased implementation milestones without deleting full scope | Release plan and acceptance
Design approval status: v2 is a review-ready proposed revision, not a supersession of confirmed Q1–Q75 decisions until reviewed and accepted. Neither the original v1 documentation nor this v2 revision grants development authorization. No application code, SQL DDL or scaffolding is included.
