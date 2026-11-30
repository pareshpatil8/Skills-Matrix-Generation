# Capability matrix (T02a)

Status legend: SRC = stated in the vendor docs/source fetched in T02a (fixtures in `contracts/`); ASM = assumed, verify in T02b with `scripts/env-check/`. Versions come from the "history" notes of the current GitLab docs (master, 19.x) and SonarQube `setSince`/`Change` entries; "none stated" means the doc gives no introduction version, so T02b must probe. Spec refs: PR-F001, F010-F013, F018, F052, F053, F060, F062 in `docs/spec/PRD_v2.md`; DEP-01, DEP-02; DRD section on source connectors (grep "updated_after", "capability detection").

## GitLab (REST v4, DEP-02)

| Capability | Endpoint | Min version / edition | Token scope / permission | Fallback if unavailable | Spec |
|---|---|---|---|---|---|
| Instance version / edition probe | `GET /version` (or `/metadata`) | none stated; `enterprise` flag, `plan` from 19.6 | any authenticated token (`read_api`) | Treat version unknown, run conservative path (offset pagination, `/changes`) | DEP-02, F001 |
| Token self-check | `GET /personal_access_tokens/self` | none stated (`granular_scopes` 19.5) | the token itself | Skip scope check, rely on first-call 401/403 and report in connection test | F001 |
| Project discovery | `GET /projects`, `/projects/:id` | all | `read_api`, membership | Operator supplies project ids | F001, F010 |
| User / identity lookup | `GET /users`, `/user` | all; admin view needs admin token | `read_api` (email only if visible/admin) | Alias reconciliation by commit email only, mark low confidence | F002, F011 |
| MR delta list | `GET /projects/:id/merge_requests?updated_after=&order_by=updated_at` | all | `read_api` | Full re-scan per project (slower) | F010-F013 |
| MR detail, commits, notes, discussions | `.../merge_requests/:iid[/commits,/notes,/discussions]` | all | `read_api` | Skip review evidence, show limitation (F010) | F010, F011 |
| MR diffs | `.../merge_requests/:iid/diffs` (preferred; `/changes` deprecated, removal in API v5) | `collapsed`/`too_large` flags 18.4; diff read rate limit 19.7 behind flag | `read_api` | Use `/changes`, then CR-04 below | F010 |
| **CR-04 truncated diff**: `overflow=true` (or `too_large`/`collapsed` files) | `.../changes` (`access_raw_diffs=true` bypasses DB limits via Gitaly, slower) | all | `read_api`; Git fetch needs `read_repository` (HTTP token) | Try `access_raw_diffs`; if still truncated, temporary shallow/partial git fetch of the MR head and base (`git fetch --depth` / `--filter=blob:none`) into a temp dir, compute diff locally, delete afterwards; mark diff completeness; if git access is denied, label evidence `diff incomplete`, never guess | F052, F053, CR-04 |
| MR approvals | `.../merge_requests/:iid/approvals`, `/approval_state` | `approvals` all; rules/`approval_state` Premium+; CE `approved` = at least one approval | `read_api` | Use only `approved_by` (works everywhere) | F010 |
| Commits, single commit, commit diff | `/repository/commits[/:sha[/diff]]` | all | `read_api` | none needed | F010, F011 |
| Compare refs | `/repository/compare?from=&to=` | all | `read_api` | Local git diff (CR-04 checkout) | F052 |
| Pipelines, jobs, test report | `/pipelines`, `/pipelines/:id/jobs`, `/pipelines/:id/test_report` | all; test report only if the project publishes JUnit reports | `read_api` | Evidence "tests where accessible" absent, shown as limitation | F010 |
| Pagination | offset (`X-Next-Page`, `X-Total`), keyset (`Link rel=next`) | keyset only on selected endpoints | n/a | Follow `X-Next-Page` until empty; never rely on `X-Total` (absent for large sets) | F012 |
| Rate limiting | `RateLimit-*` headers; 429 with `Retry-After` | self-managed admin setting; may be off | n/a | Honor `Retry-After`, back off, never fail the run on one 429 | F012, F018 |
| Webhooks (Push, Tag Push, MR, Note, Pipeline, Job, System Hook) | outbound POST | `Idempotency-Key` 17.4; `webhook-id/-timestamp/-signature` 19.0; System Hook needs admin | webhook secret in `X-Gitlab-Token` (plain text) | Scheduled delta sync reconciles missed events (U-04, F012); dedupe on `Idempotency-Key` | F012, F062 |

## SonarQube (CR-05)

| Capability | Endpoint | Min version / edition | Token scope / permission | Fallback if unavailable | Spec |
|---|---|---|---|---|---|
| Version | `GET /api/server/version` (plain text), `/api/system/status` | all (`status` since 5.2) | none for status; token otherwise | Treat as unsupported connection | F001 |
| **CR-05 capability negotiation** | `GET /api/webservices/list` (path/action presence) | 4.2 | any authenticated user | Probe each needed endpoint once; 404/unknown = capability off, UI shows it unavailable, no invented metric | F060, CR-05 |
| Edition | `GET /api/system/info` (`Edition`), admin only | all | Administer System | Infer from `webservices/list` (`api/project_pull_requests` present means Developer+) | F060 |
| Project search | `GET /api/components/search_projects` | 6.2 (page size max 500) | Browse | Operator-supplied project keys | F001, F010 |
| Project measures | `GET /api/measures/component` (coverage, bugs, vulnerabilities, code_smells, duplicated_lines_density) | 5.4; bugs/vulnerabilities/code_smells deprecated 10.4, un-deprecated 10.8 | Browse or Execute Analysis (missing permission = 404 from 2026.6) | Omit metric, show unavailable | F010, F060 |
| Issues | `GET /api/issues/search` | 3.6 | Browse | Project-level counts from measures only | F010 |
| Issue `author` | field in issues/search | all | n/a | **SCM-blame based, not a GitLab user and not MR-scoped; never use for per-developer scores without verified identity mapping and confidence** | CR-05, F060 |
| Branches | `GET /api/project_branches/list` | 6.6; Community returns main branch only (ASM) | Browse or Execute Analysis | Project-level (main branch) metrics only | F010, F060 |
| Pull requests | `GET /api/project_pull_requests/list` | Developer edition+ (ASM, closed source) | Browse | MR-linked Sonar evidence disabled, shown as unavailable | F060, CR-05 |

## Qwen (DEP-01, all ASM)

| Capability | Endpoint | Min version / edition | Auth | Fallback if unavailable | Spec |
|---|---|---|---|---|---|
| Model identity / context | `GET /v1/models` (`id`, `max_model_len` vLLM only) | ASM | ASM Bearer | Configure model id and context by hand (CR-09: verify model identity) | DEP-01, F062 |
| Chat completion | `POST /v1/chat/completions`, non-streaming | ASM OpenAI-compatible | ASM Bearer | none; adapter fails the task, circuit breaker | F018, F017 |
| JSON mode | `response_format: json_object` / `json_schema` | ASM, vLLM supports it | same | Prompt-only JSON plus strict schema validation and one repair retry (F023) | F023 |
| Truncation | `finish_reason=length` | all | n/a | Treat as failure, never parse partial JSON | F023 |
| Errors | 400 (context), 401, 429, 500, 503 | gateway-dependent | n/a | 400 = shrink prompt; 429/503 = backoff + breaker; 5xx retry bounded | F018 |
| Transport | HTTPS; HTTP only with `smg.ai.qwen.allow-plaintext-http=true` | binding (CLAUDE.md) | n/a | none | F062 |
| Concurrency | max 2 global | binding (F018) | n/a | queue | F018 |
