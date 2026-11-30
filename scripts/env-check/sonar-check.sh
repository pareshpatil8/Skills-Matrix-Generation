#!/usr/bin/env bash
# Usage: SONAR_URL=https://sonar.host SONAR_TOKEN=... ./sonar-check.sh
# Edition: /api/system/info needs Administer System; otherwise inferred from api/webservices/list.
. "$(dirname "$0")/common.sh"; need SONAR_URL SONAR_TOKEN
AUTH_CFG="user = \"$SONAR_TOKEN:\""
A="${SONAR_URL%/}"
echo "== version";     call sonar-version "$A/api/server/version"; cat "$OUT/sonar-version.body"; echo
echo "== status";      call sonar-status "$A/api/system/status"
echo "== webservices"; call sonar-webservices "$A/api/webservices/list"
echo "== edition (admin only, 401/403 is fine)"; call sonar-system-info "$A/api/system/info"
jq -r '.Edition? // "unknown (no admin)"' "$OUT/sonar-system-info.body" 2>/dev/null
for p in api/project_pull_requests api/project_branches api/measures api/issues api/components; do
  printf '%s: ' "$p"; jq -r --arg p "$p" '[.webServices[]|select(.path==$p)]|if length>0 then "present" else "ABSENT" end' "$OUT/sonar-webservices.body" 2>/dev/null || echo "unparsable"
done
echo "raw outputs in $OUT/"
