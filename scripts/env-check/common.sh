#!/usr/bin/env bash
# Shared helpers for env-check scripts. Read-only: only GET (and one tiny POST for Qwen).
# Secrets are read from env vars and handed to curl through a config on stdin, never argv.
set -u
OUT="${OUT:-env-results}"; mkdir -p "$OUT"
need() { for v in "$@"; do [ -n "${!v:-}" ] || { echo "missing env var $v" >&2; exit 2; }; done; command -v jq >/dev/null && command -v curl >/dev/null || { echo "curl and jq required" >&2; exit 2; }; }
# call <name> <url> [extra curl args]; auth config text comes from $AUTH_CFG. Writes $OUT/<name>.{headers,body,status}.
call() {
  local n="$1" u="$2"; shift 2
  printf '%s\n' "${AUTH_CFG:-}" | curl -sS -K - --max-time "${TIMEOUT:-30}" -D "$OUT/$n.headers" -o "$OUT/$n.body" \
    -w '%{http_code} %{time_total}s\n' "$@" "$u" | tee "$OUT/$n.status"
}
