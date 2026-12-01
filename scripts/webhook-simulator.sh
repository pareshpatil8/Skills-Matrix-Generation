#!/usr/bin/env bash
# Replays the contracts/gitlab/webhooks fixtures against an SMG webhook endpoint (T09).
# Usage: WEBHOOK_URL=https://smg.host/api/v1/webhooks/gitlab/<endpointId> WEBHOOK_TOKEN=... ./webhook-simulator.sh
# Optional: FIXTURES=dir  BURST=20  CURL_CA_BUNDLE=ca.pem. The token is read from the environment only (never argv) and is
# handed to curl on stdin, so it is not visible in `ps`. Needs bash, curl, jq. Exit 0 = every check passed.
set -u
: "${WEBHOOK_URL:?set WEBHOOK_URL}"; : "${WEBHOOK_TOKEN:?set WEBHOOK_TOKEN}"
FIXTURES="${FIXTURES:-$(dirname "$0")/../contracts/gitlab/webhooks}"; BURST="${BURST:-20}"
command -v curl >/dev/null && command -v jq >/dev/null || { echo "curl and jq required" >&2; exit 2; }
FAMILIES="push tag-push merge-request note-merge-request pipeline job system-hook-push"
fail=0; n=0

# send <family> <token|-> <idempotency-key>  -> prints the HTTP status. "-" sends no token.
send() {
  local fam="$1" tok="$2" key="$3"
  {
    jq -r 'to_entries[] | select(.key != "X-Gitlab-Token" and .key != "Idempotency-Key") | "header = \"\(.key): \(.value)\""' "$FIXTURES/$fam.headers.json"
    echo "header = \"Idempotency-Key: $key\""
    [ "$tok" = "-" ] || echo "header = \"X-Gitlab-Token: $tok\""
  } | curl -sS -K - --max-time 30 -o /dev/null -w '%{http_code}\n' -X POST --data-binary "@$FIXTURES/$fam.payload.json" "$WEBHOOK_URL"
}
key() { printf '%s-%s-%s' "$1" "$$" "$(date +%s%N)"; }
check() { # check <label> <expected-regex> <actual>
  n=$((n + 1))
  if [[ "$3" =~ ^($2)$ ]]; then echo "PASS  $1 ($3)"; else echo "FAIL  $1: expected $2, got $3"; fail=$((fail + 1)); fi
}

echo "== valid token: every family accepted"
for f in $FAMILIES; do check "$f" 202 "$(send "$f" "$WEBHOOK_TOKEN" "$(key "$f")")"; done

echo "== invalid and missing token"
check "wrong token" 401 "$(send push "wrong-$(date +%s%N)" "$(key bad)")"
check "no token" 401 "$(send push - "$(key none)")"

echo "== duplicate delivery"
k="$(key dup)"
check "first delivery" 202 "$(send push "$WEBHOOK_TOKEN" "$k")"
check "same Idempotency-Key again" 200 "$(send push "$WEBHOOK_TOKEN" "$k")"

echo "== out-of-order delivery (job, pipeline, push; GitLab may deliver in any order)"
for f in job pipeline push; do check "$f" 202 "$(send "$f" "$WEBHOOK_TOKEN" "$(key ooo-$f)")"; done

echo "== burst of $BURST parallel pushes (202 accepted, 429 once the endpoint rate limit is hit)"
tmp="$(mktemp)"; trap 'rm -f "$tmp"' EXIT
for i in $(seq 1 "$BURST"); do send push "$WEBHOOK_TOKEN" "$(key burst-$i)" >> "$tmp" & done; wait
ok=$(grep -c '^202$' "$tmp"); limited=$(grep -c '^429$' "$tmp")
check "burst: only 202/429 answers, at least one accepted" "yes" "$([ $((ok + limited)) -eq "$BURST" ] && [ "$ok" -ge 1 ] && echo yes || echo no)"
echo "      burst result: $ok accepted, $limited rate limited"

echo "== $((n - fail))/$n checks passed"
[ "$fail" -eq 0 ]
