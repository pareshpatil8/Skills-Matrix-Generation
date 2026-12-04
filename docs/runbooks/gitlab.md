# Runbook: GitLab compatibility and token (T50)

SMG supports the latest GitLab major and the three before it: **16.x to 19.x** (CE and EE). Rate limits are not a concern.

| Setting | Default | Effect |
|---|---|---|
| `smg.gitlab.min-major` | 16 | Below it the connection test fails (`VERSION_TOO_OLD`) and a collection run fails (not retried). |
| `smg.gitlab.max-tested-major` | 19 | Above it the test and runs proceed; the test result carries a warning in `detail`, the run logs one. |

## Token

| Need | Scope | Why |
|---|---|---|
| Read the API | `read_api` (or `api`) | All REST reads below. |
| Read the repository | `read_repository` (or `write_repository`, `api`) | Git fetch of complete diffs when GitLab truncates an MR diff. |

Webhooks need no extra scope: register them yourself (see `webhooks.md`).

Create it: GitLab, Project or Group, Settings, Access tokens, Add new token. Role Reporter or higher, scopes `read_api` and `read_repository`, set an expiry. A personal access token (User settings, Access tokens) with the same scopes also works. Paste it into the SMG source endpoint. **Test connection** names a missing scope (`missing scope: read_api`). If GitLab cannot describe the token (`/personal_access_tokens/self` unavailable), the test passes with the warning "token scopes could not be verified".

## Endpoint audit (all under `/api/v4`)

Confidence is from the GitLab docs as remembered; docs.gitlab.com was not reachable from the build host, so "high" means well-known, "medium" means check against your instance.

| Endpoint | Supported majors | Confidence | Note |
|---|---|---|---|
| `GET /version` | all (16-19) | high | Version gate. |
| `GET /personal_access_tokens/self` | 15.5+ | high | Scope check; optional. |
| `GET /projects?membership&simple&pagination=keyset` | 16-19 | medium | Keyset listing. |
| `GET /projects/:id/merge_requests` (+`updated_after`) | 16-19 | high | |
| `GET .../merge_requests/:iid/diffs` (paged) | 15.7+ | medium | Used first. No `diff_refs`; SMG reads them from the single MR when a diff is truncated. |
| `GET .../merge_requests/:iid/changes` | up to 19 (deprecated 15.7, removal tied to API v5) | medium | Fallback only on 404 of `/diffs`. |
| `GET .../merge_requests/:iid/commits`, `/discussions` | 16-19 | high | |
| `GET .../merge_requests/:iid/approvals` | 16-19 | medium | Premium/Ultimate data; a 403/404 is recorded as a coverage gap. |
| `GET .../repository/commits`, `.../pipelines`, `.../pipelines/:id`, `.../pipelines/:id/jobs` | 16-19 | high | |
| `git fetch` over HTTPS | 16-19 | high | Needs `read_repository`. |

Per-major fixtures: `contracts/gitlab/majors/<major>/` (diffs, changes, version). Their optional keys (`collapsed`, `generated_file`, `too_large`, `overflow`) vary by major as an approximation; the readers use only paths, `diff` and the optional truncation flags.
