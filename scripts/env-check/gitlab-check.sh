#!/usr/bin/env bash
# Usage: GITLAB_URL=https://gitlab.host GITLAB_TOKEN=... ./gitlab-check.sh [project-id]
. "$(dirname "$0")/common.sh"; need GITLAB_URL GITLAB_TOKEN
AUTH_CFG="header = \"PRIVATE-TOKEN: $GITLAB_TOKEN\""
A="${GITLAB_URL%/}/api/v4"
echo "== version";      call gitlab-version "$A/version"
echo "== token scopes"; call gitlab-token-self "$A/personal_access_tokens/self"
jq -r '"scopes: \(.scopes|join(","))  expires: \(.expires_at)  active: \(.active)"' "$OUT/gitlab-token-self.body" 2>/dev/null
P="${1:-}"
if [ -n "$P" ]; then
  echo "== one MR page (project $P)"
  call gitlab-mr-page "$A/projects/$P/merge_requests?state=all&order_by=updated_at&sort=desc&per_page=20&page=1"
  grep -iE '^(x-total|x-next-page|x-per-page|ratelimit|link|retry-after)' "$OUT/gitlab-mr-page.headers"
else
  echo "== one MR page: skipped (pass a project id or url-encoded path as \$1)"
fi
jq -r '"version \(.version) enterprise=\(.enterprise)"' "$OUT/gitlab-version.body" 2>/dev/null
echo "raw outputs in $OUT/ (headers may contain request ids; review before sharing, they hold no token)"
