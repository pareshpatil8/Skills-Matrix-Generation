# Environment checks (T02b, run by the user)

Read-only probes of the real GitLab, SonarQube, Qwen and Oracle. They contain no business logic. Needs `bash`, `curl`, `jq` (and `sqlplus` for Oracle). Tokens come from env vars only (they are passed to curl on stdin, so they do not appear in `ps`). Run from this directory; each script writes raw files to `./env-results/` (`<name>.headers`, `.body`, `.status` = HTTP code and seconds). Set `OUT=/path` to change the folder. For a private CA export `CURL_CA_BUNDLE=/path/ca.pem`.

1. GitLab (token with `read_api`):
   `GITLAB_URL=https://gitlab.company GITLAB_TOKEN=... ./gitlab-check.sh <project-id-or-url-encoded-path>`
2. SonarQube (user token; an admin token also reveals the edition):
   `SONAR_URL=https://sonar.company SONAR_TOKEN=... ./sonar-check.sh`
3. Qwen (HTTPS; add `ALLOW_HTTP=1` only for a plaintext test server; `QWEN_MODEL` optional):
   `QWEN_URL=https://qwen.company QWEN_API_KEY=... ./qwen-check.sh`
4. Oracle 19c, as the application user (run `mkdir env-results` first): `sqlplus -L smg_user@//dbhost:1521/SERVICE @oracle-check.sql` (output in `env-results/oracle-check.txt`).

Send back the `env-results/` folder after reading it once: bodies contain real project and user names; no tokens are stored. Compare against `contracts/` and `docs/execution/capability-matrix.md`.
- Tokens must not contain `"` or `\` (curl config quoting); rotate such a token or pass it via a file.
