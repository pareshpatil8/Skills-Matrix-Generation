#!/usr/bin/env bash
# Read-only smoke check (PR-F045). Usage: smoke.sh <base-url>   e.g. https://smg.example.internal
# Optional: SMG_SMOKE_SESSION=<SESSION cookie value of an existing login> to also check /api/v1/system/info = 200;
#           SMOKE_INSECURE=1 to accept a self-signed certificate (diagnosis only).
set -u
base="${1:?usage: smoke.sh <base-url>}"; base="${base%/}"
curl_opts=(-sS -o /tmp/smg-smoke.$$ -w '%{http_code}' --max-time 15)
[ "${SMOKE_INSECURE:-}" = 1 ] && curl_opts+=(-k)
fail=0
trap 'rm -f /tmp/smg-smoke.$$' EXIT
check() { # name ok(0/1) detail
  if [ "$2" = 0 ]; then echo "PASS $1"; else echo "FAIL $1 ($3)"; fail=1; fi
}
code=$(curl "${curl_opts[@]}" "$base/actuator/health" 2>/dev/null); body=$(cat /tmp/smg-smoke.$$ 2>/dev/null)
[ "$code" = 200 ] && [[ "$body" == *'"UP"'* ]]; check "health" $? "status $code"
code=$(curl "${curl_opts[@]}" "$base/actuator/health/readiness" 2>/dev/null)
[ "$code" = 200 ]; check "readiness" $? "status $code"
code=$(curl "${curl_opts[@]}" "$base/login" 2>/dev/null); body=$(cat /tmp/smg-smoke.$$ 2>/dev/null)
[ "$code" = 200 ] && [[ "$body" == *'<app-root'* ]]; check "login page (SPA shell)" $? "status $code"
code=$(curl "${curl_opts[@]}" "$base/api/v1/system/info" 2>/dev/null)
if [ -n "${SMG_SMOKE_SESSION:-}" ]; then
  code=$(curl "${curl_opts[@]}" -H "Cookie: SESSION=${SMG_SMOKE_SESSION}" "$base/api/v1/system/info" 2>/dev/null)
  body=$(cat /tmp/smg-smoke.$$ 2>/dev/null)
  [ "$code" = 200 ] && [[ "$body" == *'"version"'* ]]; check "system info (session)" $? "status $code"
else
  [ "$code" = 401 ]; check "system info is protected (401 without session)" $? "status $code"
fi
# Webhook over plain http must be refused (403, a redirect, or no http listener at all).
hook="${base/#https:/http:}/api/v1/webhooks/gitlab/1"
code=$(curl "${curl_opts[@]}" -X POST -H 'Content-Type: application/json' -d '{}' "$hook" 2>/dev/null)
case "$code" in 403|301|302|307|308|000) r=0;; *) r=1;; esac; check "webhook refused over http" $r "status $code"
exit $fail
