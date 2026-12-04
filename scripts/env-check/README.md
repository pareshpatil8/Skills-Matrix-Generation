# Environment checks (T02b, run by the user)

Read-only probes of the real GitLab, SonarQube, Qwen and Oracle. They contain no business logic. Needs `bash`, `curl`, `jq` (and `sqlplus` for Oracle). Tokens come from env vars only (they are passed to curl on stdin, so they do not appear in `ps`). Run from this directory; each script writes raw files to `./env-results/` (`<name>.headers`, `.body`, `.status` = HTTP code and seconds). Set `OUT=/path` to change the folder. For a private CA export `CURL_CA_BUNDLE=/path/ca.pem`.

1. GitLab (token with `read_api` and `read_repository`; see `docs/runbooks/gitlab.md`):
   `GITLAB_URL=https://gitlab.company GITLAB_TOKEN=... ./gitlab-check.sh <project-id-or-url-encoded-path>`
2. SonarQube (user token; an admin token also reveals the edition):
   `SONAR_URL=https://sonar.company SONAR_TOKEN=... ./sonar-check.sh`
3. Qwen (HTTPS; add `ALLOW_HTTP=1` only for a plaintext test server; `QWEN_MODEL` optional):
   `QWEN_URL=https://qwen.company QWEN_API_KEY=... ./qwen-check.sh`
4. Oracle 19c, as the application user (run `mkdir env-results` first): `sqlplus -L smg_user@//dbhost:1521/SERVICE @oracle-check.sql` (output in `env-results/oracle-check.txt`).

Send back the `env-results/` folder after reading it once: bodies contain real project and user names; no tokens are stored. Compare against `contracts/` and `docs/execution/capability-matrix.md`.
- Tokens must not contain `"` or `\` (curl config quoting); rotate such a token or pass it via a file.

## CPU fallback benchmark (T18, DEP-04; run on the Windows 16 GB machine)

Measures the local fallback model on 20 labelled triage cases (`contracts/fallback/triage-cases.json`): latency p50/p95, agreement with the labels and, optionally, peak memory. It needs only Java 21, the built `smg-app.jar` and a running OpenAI-compatible local server (llama.cpp `llama-server`, Ollama or similar). No database, no GitLab, no Qwen.

1. Start the fallback server on localhost with the candidate model, for example `llama-server -m model.gguf --port 8081`. Plain `http://` is accepted for localhost only.
2. From the repository root (so the default cases path resolves):
   `java -cp backend\smg-app\target\smg-app.jar -Dloader.main=com.smg.ai.FallbackBenchmark org.springframework.boot.loader.launch.PropertiesLauncher --base-url=http://localhost:8081 --model=<model id as the server reports it> [--cases=FILE] [--out=env-results] [--server-pid=PID]`
3. Output: a summary line and `env-results/fallback-benchmark-<model>-<UTC time>.json` (per-case verdict, agreement, latency, errors; no case text). An API key, if the server needs one, goes in env `SMG_FALLBACK_API_KEY`.
4. `peakRssKb` is filled only on Linux with `--server-pid` (reads `VmHWM`). On Windows read the server's peak working set in Task Manager or `Get-Process <name> | Select PeakWorkingSet64` during the run and note it next to the report.
5. Send back the JSON. The 20 cases are synthetic; add real anonymised cases before treating agreement as a qualification result.

Authority stays `TRIAGE_ONLY` (`smg.ai.fallback.authority`). `SEMANTIC_QUALIFIED` makes startup fail unless an admin has stored a qualification for that model id: `INSERT INTO fallback_qualification (model_identifier, sample_size, agreement, qualified_by) VALUES ('<model id>', 20, 0.95, '<who>');`. The benchmark never writes this record.

## Webhooks (T09, T09-ENV)

Runbook: `docs/runbooks/webhooks.md`; report template: `docs/runbooks/webhooks-report-template.md`. Needs `bash`, `curl`, `jq`; secrets only from env vars.

- `scripts/webhook-simulator.sh` replays the 7 fixtures from `contracts/gitlab/webhooks/` against one SMG endpoint: valid token, wrong and missing token, a duplicate, out-of-order delivery and a burst. `WEBHOOK_URL=https://smg/api/v1/webhooks/gitlab/<id> WEBHOOK_TOKEN=... scripts/webhook-simulator.sh` (`BURST=20`, `FIXTURES=dir` optional). Exit 0 = all checks passed. Idempotency keys are generated per delivery because the fixtures share one.
- `verify-webhooks.sh` (here): `SMG_URL SMG_USER SMG_PASSWORD SOURCE_ID GITLAB_URL GITLAB_TOKEN GITLAB_PROJECT [HOOK_ID] ./verify-webhooks.sh`. Creates a throwaway branch, commit, MR, note and pipeline in the test project, waits until SMG shows each event PROCESSED, optionally has GitLab resend a delivery (deduplication), cleans up and writes `env-results/webhooks-report.md`.
