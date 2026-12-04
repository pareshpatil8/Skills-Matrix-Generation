#!/usr/bin/env bash
# Secret scan of the whole git history (all refs) with gitleaks. Findings are redacted in the report.
# Usage: scripts/security/secrets.sh [--no-allowlist]   exit 0 = no findings, 1 = findings.
source "$(dirname "$0")/common.sh"
cfg=(--config /cfg/gitleaks.toml)
[ "${1:-}" = "--no-allowlist" ] && cfg=()
git_dir="$(git -C "$ROOT" rev-parse --git-common-dir)"; top="$(cd "$git_dir/.." && pwd)"
docker run --rm "${DOCKER_NET[@]}" -v "$top:/repo:ro" -v "$ROOT/scripts/security:/cfg:ro" -v "$OUT:/out" \
  zricethezav/gitleaks:latest git --no-banner --redact=100 "${cfg[@]}" \
  --report-format json --report-path /out/gitleaks.json /repo
echo "gitleaks: no findings (report: $OUT/gitleaks.json)"
