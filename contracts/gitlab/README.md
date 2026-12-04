# GitLab contract fixtures (T02a)

Source-backed: every JSON body below is the example from the GitLab docs (master, 19.x at fetch time), with hostnames rewritten to `gitlab.example.internal`. Doc base: `https://gitlab.com/gitlab-org/gitlab/-/raw/master/doc/` (shortened `DOC/`). Example values are illustrative, not coherent across files (ids differ). Status: SRC = doc example verbatim; DER = derived from a doc example (reason given).

| Endpoint | File | Status | Doc source |
|---|---|---|---|
| `GET /version` (`/metadata`) | `version.json` | SRC | `DOC/api/metadata.md` |
| `GET /projects` | `projects-list.json` | SRC | `DOC/api/projects.md` "List projects" |
| `GET /projects/:id` | `project.json` | SRC | `DOC/api/projects.md` "Retrieve a project" |
| `GET /users` | `users-list.json` | SRC | `DOC/api/users.md` "As a regular user" |
| `GET /user` | `user-current.json` | SRC | `DOC/api/users.md` "Retrieve the current user" |
| `GET /personal_access_tokens/self` | `token-self.json` | DER (PAT list example, one token, scope `read_api`) | `DOC/api/personal_access_tokens.md` |
| `GET /projects/:id/merge_requests?updated_after=<ISO8601>&order_by=updated_at&sort=asc` | `mr-list.json` | SRC (`updated_after` is a documented filter; response shape unchanged) | `DOC/api/merge_requests.md` "List project merge requests" |
| `GET /projects/:id/merge_requests/:iid` | `mr-single.json` | SRC | same, "Retrieve a merge request" |
| `GET .../merge_requests/:iid/changes` (deprecated, API v5 removal) | `mr-changes.json` | SRC | same, "Retrieve merge request changes" |
| same, diff exceeds limits (CR-04) | `mr-changes-overflow.json` | DER: `overflow=true`, per-file `diff=""`, `too_large=true`. Doc says `overflow` is set when limits apply; `too_large` since 18.4 | same |
| `GET .../merge_requests/:iid/diffs` | `mr-diffs.json` | SRC | same, "List merge request diffs" |
| `GET .../merge_requests/:iid/commits` | `mr-commits.json` | SRC | same, "Retrieve merge request commits" |
| `GET .../merge_requests/:iid/notes` | `mr-notes.json` | DER (doc has only the single-note example, wrapped in an array) | `DOC/api/notes.md` "Merge requests" |
| `GET .../merge_requests/:iid/discussions` | `mr-discussions.json` | SRC | `DOC/api/discussions.md` "List all merge request discussion items" |
| `GET .../merge_requests/:iid/approvals` (EE / CE) | `mr-approvals-ee.json`, `mr-approvals-ce.json` | SRC | `DOC/api/merge_request_approvals.md` "Retrieve approval state..." |
| `GET .../merge_requests/:iid/approval_state` | `mr-approval-state.json` | SRC | same, "Retrieve approval details..." |
| `GET /projects/:id/repository/commits` | `commits-list.json` | SRC | `DOC/api/commits.md` |
| `GET .../repository/commits/:sha` | `commit-single.json` | SRC | same |
| `GET .../repository/commits/:sha/diff` | `commit-diff.json` | DER: doc example is cut off mid-string; closed and completed with the attributes from the doc's own response table | same, "Retrieve commit diff" |
| `GET .../repository/compare?from=&to=` | `compare.json` | SRC | `DOC/api/repositories.md` |
| `GET .../pipelines` | `pipelines-list.json` | SRC | `DOC/api/pipelines.md` |
| `GET .../pipelines/:id` | `pipeline-single.json` | SRC | same |
| `GET .../pipelines/:id/jobs` | `pipeline-jobs.json` | SRC | `DOC/api/jobs.md` |
| `GET .../pipelines/:id/test_report` | `pipeline-test-report.json` | SRC | `DOC/api/pipelines.md` |
| Offset pagination headers | `pagination-offset.headers.json` | SRC (doc sample, URLs adapted) | `DOC/api/rest/_index.md` |
| Keyset pagination `Link` | `pagination-keyset.headers.json` | SRC | same |
| Rate-limit headers | `rate-limit.headers.json` | DERIVED (RateLimit-Observed value differs from doc: 27 vs 67) | `DOC/administration/settings/user_and_ip_rate_limits.md` |
| 429 response | `rate-limit-429.response.json` | SRC (plain-text body default `Retry later`; `Retry-After`, `RateLimit-ResetTime`) | same |
| Webhook payload + headers | `webhooks/<family>.payload.json`, `webhooks/<family>.headers.json` | payload SRC; headers DER (names per the doc table, values are placeholders; `X-Gitlab-Token` is `REPLACE_WITH_WEBHOOK_SECRET`) | `DOC/user/project/integrations/webhook_events.md`, `webhooks.md` ("Delivery headers") |

Webhook families: `push`, `tag-push`, `merge-request` (complete `open` example), `note-merge-request` (Note Hook on an MR), `pipeline`, `job`, `system-hook-push` (`X-Gitlab-Event: System Hook`; payload from `DOC/administration/system_hooks.md`).

Notes for implementers:
- Webhook header table (docs): `Idempotency-Key` (17.4+, stable across retries, same as `webhook-id`), `X-Gitlab-Event-UUID`, `X-Gitlab-Webhook-UUID`, `X-Gitlab-Instance`, `X-Gitlab-Token` (plain text, only if a secret is set), `webhook-timestamp`/`webhook-signature` (19.0+, signing token optional). Job events can arrive out of order; use `build_status_changed_at`.
- Offset pagination: `per_page` max 100; keyset has no `X-Total`.
- Both MR diff endpoints share size limits; rate limit on diff reads is behind a feature flag from 19.7.

Per-major fixtures (T50): `majors/<16..19>/{version,mr-diffs,mr-changes}.json`, DER from `mr-diffs.json`/`mr-changes.json` with the optional per-file keys and `overflow` varied by major (exact introduction versions not verified against the docs). `token-self.json` lists `read_api` and `read_repository`.
