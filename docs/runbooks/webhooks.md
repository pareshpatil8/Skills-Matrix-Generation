# Runbook: GitLab webhooks into SMG (T09, T09-ENV)

Webhooks only make SMG sync sooner. A lost webhook loses nothing: the scheduled delta sync reads from its cursors. The webhook payload is never used as data.

## 1. Prerequisites
- A GitLab source endpoint exists in SMG (kind GITLAB, enabled). Note its id (`SOURCE_ID`).
- SMG is reachable from GitLab over **HTTPS** (see step 5). Plain HTTP is refused (403) unless `smg.sources.allow-plaintext-http=true`, which is for tests only: GitLab sends the secret in clear text.
- An SMG user with `MANAGE_SOURCES`, and a test GitLab project (Maintainer) with a trivial `.gitlab-ci.yml`.

## 2. Set the webhook secret in SMG
Choose a random secret of 16 to 255 characters (for example `openssl rand -hex 32`). It is write-only: SMG stores it AES-GCM encrypted and never returns it.
`PUT /api/v1/sources/{SOURCE_ID}/webhook-secret` with `{"secret":"..."}` (session cookie plus `X-XSRF-TOKEN`, as the UI does). Repeat to rotate: update GitLab right after, deliveries with the old secret get 401 until then.
`GET /api/v1/sources/{SOURCE_ID}/webhook-secret` returns `{"configured":true|false}`. Every change is audited (`WEBHOOK_SECRET_SET`, no value).

## 3. Create the webhook in GitLab
Project, Settings, Webhooks, Add new webhook:
- URL: `https://<smg-host>/api/v1/webhooks/gitlab/<SOURCE_ID>`
- Secret token: the secret from step 2 (GitLab sends it as `X-Gitlab-Token`).
- Triggers: Push events, Tag push events, Merge request events, Comments, Pipeline events, Job events (system hooks: Admin, System Hooks, same URL and secret).
- Enable SSL verification. For a private CA, GitLab must trust SMG's certificate chain.
- Use "Test" to send a push event: expect `202`.

## 4. What SMG answers
| Status | Meaning |
|---|---|
| 202 `accepted` | stored in the inbox, sync follows within seconds |
| 202 `ignored` | event family not supported, not stored |
| 200 `duplicate` | same `Idempotency-Key` (else `X-Gitlab-Event-UUID`, else body hash) already stored; no new row |
| 401 | wrong, missing or unconfigured token, unknown or disabled endpoint (audited `WEBHOOK_REJECTED`) |
| 403 | plain HTTP |
| 413 / 400 / 429 | body over `smg.webhook.max-body-bytes` (1 MiB), body not a JSON object, over `smg.webhook.rate-limit-per-minute` (600 per endpoint) or `smg.webhook.client-rate-limit-per-minute` (3000 per client IP) |

Operators can inspect the inbox with `GET /api/v1/sources/{SOURCE_ID}/webhook-events?limit=50` (status, reason, no payload).

## 5. HTTPS and firewall path
- GitLab server to SMG: TCP 443 (or the reverse proxy's port) must be open from the GitLab host(s) to the SMG host or its OpenShift route. GitLab blocks webhooks to local addresses by default: an admin must allow it (Admin, Settings, Network, Outbound requests: allow requests to the local network, or list the SMG host).
- Terminate TLS at SMG or at a reverse proxy/route. Prod defaults to `none`; behind a proxy set `SERVER_FORWARD_HEADERS_STRATEGY=framework` and forward `X-Forwarded-Proto`, otherwise SMG sees http and answers 403. Forwarded headers are trusted only when SMG is reachable through the router or reverse proxy alone: block direct access to the pod or host port, or a client can forge `X-Forwarded-Proto` and `X-Forwarded-For`.
- The per-client limit and the bad-token audit (one row per client IP, endpoint and minute, counting the suppressed ones) use the client IP that the proxy forwards; without forwarded headers every hook shares the proxy's IP, so raise `smg.webhook.client-rate-limit-per-minute` to cover all hooks.
- Do not expose `/api/v1/webhooks/gitlab/*` more widely than needed; restrict the source to the GitLab hosts at the firewall.

## 6. Verify (T09-ENV)
1. `scripts/webhook-simulator.sh` (no GitLab needed): `WEBHOOK_URL=https://<smg-host>/api/v1/webhooks/gitlab/<SOURCE_ID> WEBHOOK_TOKEN=<secret> scripts/webhook-simulator.sh`.
2. `scripts/env-check/verify-webhooks.sh` (needs `SMG_URL SMG_USER SMG_PASSWORD SOURCE_ID GITLAB_URL GITLAB_TOKEN GITLAB_PROJECT`, optional `HOOK_ID`): triggers push, MR, note and pipeline on the test project and polls SMG until each is PROCESSED.
3. Fill `docs/runbooks/webhooks-report-template.md` from the script's `env-results/webhooks-report.md`, including the manual check that the processed push appears in the next delta sync. Attach it to T30 release evidence.

## 7. Troubleshooting
- Always 401: secret mismatch (rotate again), endpoint disabled, or trailing space in GitLab's field.
- Events stay RECEIVED: the drain is off or stuck (`smg.webhook.drain-cron`, default every 2 s). Events in PROCESSING for over 10 minutes are retaken automatically.
- FAILED with a reason: the delta submission failed; the scheduled delta sync still covers the project.
- IGNORED "project not tracked": the project is not an ACTIVE GitLab project of that endpoint (discovery scope).
