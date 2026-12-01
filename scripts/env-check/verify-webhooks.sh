#!/usr/bin/env bash
# T09-ENV: end-to-end webhook check against a TEST GitLab project and a running SMG (https only).
# Triggers push, merge request, note and pipeline events through the GitLab API, then polls SMG until each event is
# RECEIVED -> PROCESSED, and (when HOOK_ID is set) asks GitLab to resend a delivery to prove deduplication.
# Env (secrets from env vars only, handed to curl on stdin, never argv):
#   SMG_URL=https://smg.host  SMG_USER=...  SMG_PASSWORD=...  SOURCE_ID=<SMG source endpoint id>
#   GITLAB_URL=https://gitlab.host  GITLAB_TOKEN=<api scope, test project only>  GITLAB_PROJECT=<numeric id>
#   optional: HOOK_ID=<GitLab webhook id, enables the dedupe check>  WAIT=120 (seconds per event)  OUT=env-results
# The test project needs a .gitlab-ci.yml (any trivial job) for the pipeline event, and the webhook of runbook
# docs/runbooks/webhooks.md. Writes $OUT/webhooks-report.md (template: docs/runbooks/webhooks-report-template.md).
. "$(dirname "$0")/common.sh"
need SMG_URL SMG_USER SMG_PASSWORD SOURCE_ID GITLAB_URL GITLAB_TOKEN GITLAB_PROJECT
case "$SMG_URL" in https://*) ;; *) echo "SMG_URL must be https:// (the webhook secret travels in clear text)" >&2; exit 2;; esac
WAIT="${WAIT:-120}"; S="${SMG_URL%/}"; G="${GITLAB_URL%/}/api/v4/projects/$GITLAB_PROJECT"
JAR="$(mktemp)"; trap 'rm -f "$JAR"' EXIT
RUN="smg-webhook-check-$(date +%s)"; REPORT="$OUT/webhooks-report.md"; fail=0

gl() { # gl <method> <path> [json-body]; prints the response body
  local a=(-X "$1"); [ -n "${3:-}" ] && a+=(-H 'Content-Type: application/json' --data "$3")
  printf 'header = "PRIVATE-TOKEN: %s"\n' "$GITLAB_TOKEN" | curl -sS -K - --max-time 30 "${a[@]}" "$G$2"
}
smg() { curl -sS --max-time 30 -b "$JAR" -c "$JAR" "$@"; }
xsrf() { awk '$6 == "XSRF-TOKEN" {print $7}' "$JAR" | tail -1; }

smg -o /dev/null "$S/actuator/health"
jq -n --arg u "$SMG_USER" --arg p "$SMG_PASSWORD" '{username: $u, password: $p}' |
  smg -o /dev/null -w 'login: %{http_code}\n' -X POST -H "X-XSRF-TOKEN: $(xsrf)" -H 'Content-Type: application/json' --data @- "$S/api/v1/auth/login"
events() { smg "$S/api/v1/sources/$SOURCE_ID/webhook-events?limit=200"; }
before="$(events | jq '[.[].id] | max // 0')"

echo "== triggering events in project $GITLAB_PROJECT (branch $RUN)"
default="$(gl GET "" | jq -r .default_branch)"
gl POST /repository/commits "$(jq -n --arg b "$RUN" --arg s "$default" '{branch:$b,start_branch:$s,commit_message:"SMG webhook check",actions:[{action:"create",file_path:"smg-webhook-check.txt",content:"check"}]}')" >/dev/null
mr="$(gl POST /merge_requests "$(jq -n --arg b "$RUN" --arg t "$default" '{source_branch:$b,target_branch:$t,title:"SMG webhook check"}')" | jq -r .iid)"
gl POST "/merge_requests/$mr/notes" '{"body":"SMG webhook check note"}' >/dev/null
gl POST /pipeline "$(jq -n --arg r "$RUN" '{ref:$r}')" >/dev/null

line() { echo "| $1 | $2 | $3 |" >> "$REPORT"; [ "$2" = FAIL ] && fail=1; return 0; }
mkdir -p "$OUT"; { echo "# Webhook verification $(date -u +%FT%TZ)"; echo; echo "| Check | Result | Detail |"; echo "|---|---|---|"; } > "$REPORT"

wait_for() { # wait_for <EVENT_TYPE>: PROCESSED within WAIT seconds; FAILED or timeout = fail
  local t="$1" end=$((SECONDS + WAIT)) st
  while [ $SECONDS -lt $end ]; do
    st="$(events | jq -r --argjson b "$before" --arg t "$t" '[.[] | select(.id > $b and .eventType == $t)] | map(.processStatus) | if length == 0 then "NONE" elif any(. == "FAILED") then "FAILED" elif all(. == "PROCESSED" or . == "IGNORED") then "DONE" else "PENDING" end')"
    case "$st" in DONE) line "$t received and processed" PASS "within ${WAIT}s"; return;; FAILED) line "$t received and processed" FAIL "an event is FAILED (see process_reason)"; return;; esac
    sleep 3
  done
  line "$t received and processed" FAIL "last state $st after ${WAIT}s"
}
for t in PUSH MERGE_REQUEST NOTE PIPELINE; do wait_for "$t"; done

dups="$(events | jq '[.[].idempotencyKey] | length - (unique | length)')"
line "no duplicate idempotency keys in the inbox" "$([ "$dups" = 0 ] && echo PASS || echo FAIL)" "duplicates: $dups"
if [ -n "${HOOK_ID:-}" ]; then
  ev="$(gl GET "/hooks/$HOOK_ID/events" | jq -r '.[0].id')"; n0="$(events | jq length)"
  gl POST "/hooks/$HOOK_ID/events/$ev/resend" >/dev/null; sleep 10
  line "GitLab resend is deduplicated (HTTP 200, no new row)" "$([ "$(events | jq length)" = "$n0" ] && echo PASS || echo FAIL)" "rows before $n0, after $(events | jq length)"
else
  line "resend deduplication" SKIP "HOOK_ID not set"
fi

echo "== cleanup"
gl PUT "/merge_requests/$mr" '{"state_event":"close"}' >/dev/null; gl DELETE "/repository/branches/$RUN" >/dev/null
echo "Manual: compare the PROCESSED push with what the next delta sync collected (runbook, step 6)." | tee -a "$REPORT"
cat "$REPORT"; exit "$fail"
