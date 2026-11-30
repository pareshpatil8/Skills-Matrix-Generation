# SMG threat model (T03)

STRIDE per trust zone (DRD §3.2, §30). Decisions: D-06 (Qwen HTTPS, HTTP only behind `smg.ai.qwen.allow-plaintext-http=true`), CR-09, D-05 (indefinite retention). Data model: `data-model.md`.
Mitigation column names the owning task; "AT-nn" = DRD acceptance test. S/T/R/I/D/E = Spoofing, Tampering, Repudiation, Information disclosure, Denial of service, Elevation of privilege.

## Trust zones and flows
| Zone | Contents | Crosses to |
|---|---|---|
| Z1 Management | Browser, Angular. No tokens, secrets or scoring internals. | Z2 over HTTPS (session cookie) |
| Z2 Application | Spring Boot API, session/RBAC, reports, SSE | Z3 (in-process/worker), Z4 (JDBC), Z5 (HTTPS/HTTP) |
| Z3 Analysis | Temp checkout/diff workspace, deterministic extractors, CPU fallback | Z5 GitLab (git fetch), Qwen; Z4 |
| Z4 Data | Oracle schema (owner + runtime user), backups | — |
| Z5 External internal | GitLab, SonarQube, Qwen | Z2 webhooks (GitLab → SMG) |

## STRIDE
| # | Zone | Asset / flow | STRIDE | Threat | Mitigation | Owner |
|---|---|---|---|---|---|---|
| 1 | Z1→Z2 | Login, session | S | Credential stuffing, session hijack | Password hashing (bcrypt/argon2), lockout via `failed_login_count`, server-side sessions with expiry and revoke (`SPRING_SESSION`), `Secure`/`HttpOnly`/`SameSite` cookie, session id rotated on login | T05 |
| 2 | Z1→Z2 | State-changing requests | T/S | CSRF, session replay | CSRF token for cookie sessions, revoke all sessions of a user by principal | T05 |
| 3 | Z2 | Individual assessments | I/E | Unauthorised viewing; horizontal access to other teams | Server-side RBAC on every endpoint and SSE stream, permission catalog (`app_permission`), negative permission tests (AT-17) | T05, T26 |
| 4 | Z2 | RBAC admin | E/R | Self-grant of roles, unaudited changes | Role grants need USER_ADMIN, `granted_by` recorded, CONFIG audit event; last admin cannot be removed | T05, T28 |
| 5 | Z2 | Exports | I/R | Mass extraction, source code or secrets in files | Separate EXPORT permission, whitelisted fields, server-side masking, no code in ordinary exports, `audit_event`+`export_audit` written before build (AT-17, AT-18) | T28 |
| 6 | Z2 | Methodology activation | T/E | Unauthorised score manipulation | METHOD_APPROVE permission, versioned immutable methodology, `method_approval` record, prospective activation only (AT-13) | T22 |
| 7 | Z2 | API input | T | SQL/HTML injection | Parameterised JDBC only, request validation, Angular contextual escaping, OpenAPI schema validation | T04, all |
| 8 | Z2/Z4 | Credential aliases | I | GitLab/Sonar tokens leaked from DB, API, logs | AES-GCM ciphertext in `credential_alias` with key outside DB (env/keystore, `key_id` for rotation); never returned by API (write-only field); log redaction; admin-only routes; rotation runbook | T06, T29 |
| 9 | Z5→Z2 | Webhook endpoint | S/T/D | Forged or replayed events, flooding | Per-endpoint secret compared constant-time with `X-Gitlab-Token` (plain text by GitLab design: require HTTPS); `Idempotency-Key` dedupe (`source_event` uq); body size limit + rate limit; webhook only triggers a sync, never trusted as data source of truth (scheduled delta reconciles) | T09 |
| 10 | Z2→Z5 | Qwen over HTTPS | S/I | MITM, wrong model | Truststore for internal CA, hostname verification on, optional mTLS; verify model identity at startup (CR-09) | T17 |
| 11 | Z2→Z5 | Qwen over HTTP (D-06) | I/T | Source snippets and prompts readable/modifiable on the network | Off unless flag set; startup fails without it; WARN log, audit event, UI-14 banner, health label "transport: HTTP (plaintext)"; source minimisation (only needed spans) | T17, T26, T29 |
| 12 | Z3 | Source code handling / prompt injection | T/E | Comments/README instruct the model; fabricated evidence | Code treated as data, fixed instruction boundary, JSON schema output, deterministic source-backed validator, quarantine (AT-08) | T16, T19 |
| 13 | Z3 | Temp source cache | I | Checkouts left on disk (Windows desktops, pod volumes) | Per-task temp dir under configured root, deleted in `finally`; startup sweep of stale dirs; ephemeral volume on OpenShift; no permanent checkout (DRD §30 [C]) | T07, T16, T29 |
| 14 | Z3 | Analysis egress | I | Exfiltration from analysis zone | Outbound allow-list to configured GitLab/Sonar/Qwen only (OpenShift NetworkPolicy, Windows firewall rule in runbook) | T29 |
| 15 | Z4 | Audit tamper resistance | T/R | Audit rows altered or deleted to hide actions | Runtime DB user has SELECT, INSERT only on `audit_event` (tested on H2, runbook on Oracle); application has no update/delete path; schema owner credentials held by DBA only | T03 (grants model), T05, T29 |
| 16 | Z4 | Assessment history | T | Snapshots edited after finalisation | Insert-only class I tables + no UPDATE grants; snapshot immutability tests | T24, T29 |
| 17 | Z4 | Schema shared by two deployments | T/D | Dev workstation dispatches against prod queue | `execution_domain` single-row claim, startup refusal on mismatch (CR-09) | T04 |
| 18 | Z2/Z3 | Logs and telemetry | I | Secrets/source in logs or `task_attempt` | Redaction filter, no prompt/response bodies in logs, `failure_reason` free of source | T04, T17 |
| 19 | Z2 | Shared tasks / Qwen slots | D | Duplicate calls, slot exhaustion, stuck leases | Unique compatibility fingerprint, expiring leases, 2-row `api_slot_lease`, breaker, idempotent accept (AT-06, AT-07) | T12, T13, T17 |
| 20 | Z4 | Indefinite retention (D-05) | I | Growing store of employee assessment data | Least-privilege grants, backup governance, export controls; CR-10 compaction designed-for, not enabled | T29 (runbook), CR-10 deferred |
| 21 | Z2 | Repudiation of job control | R | Who cancelled/started runs | JOB_CONTROL audit events with correlation id | T13, T14 |

## Residual risks
1. **HTTP plaintext to Qwen (D-06 risk exception):** if enabled, source snippets cross the network unencrypted. Accepted only by a signed risk exception in the runbook; remediation is a TLS reverse proxy. Owner: user/security, T29.
2. Schema owner / DBA can still alter audit rows. A hash chain over `audit_event` (tamper evidence) is a T05 option, not in V1.
3. Webhook token is a shared secret sent in plain header; HTTPS is required, signature headers (GitLab 19.0+) adopted when available (T09).
4. Credential encryption key lives on the host (env/keystore); host compromise exposes secrets. Mitigated by OS hardening and rotation (T29).
5. H2 differs from Oracle in locking; concurrency guarantees are trusted only after `oracle-it` passes (T02b).
6. Indefinite retention increases privacy impact until CR-10 is approved by HR/legal.
7. Temp-cache cleanup can fail on crash or Windows file locks; startup sweep mitigates, does not eliminate.
