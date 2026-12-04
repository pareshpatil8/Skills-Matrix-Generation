# Sourced by the other scripts. Output goes to target/security (git-ignored). Requires: docker, mvn, npm, curl.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
OUT="${SECURITY_OUT:-$ROOT/target/security}"
mkdir -p "$OUT"
# Pass an outbound proxy and CA bundle into containers when the host needs them (never disables TLS verification).
DOCKER_NET=()
if [ -n "${HTTPS_PROXY:-}" ]; then DOCKER_NET+=(--network host -e HTTPS_PROXY); fi
if [ -n "${SSL_CERT_FILE:-}" ] && [ -f "$SSL_CERT_FILE" ]; then DOCKER_NET+=(-e SSL_CERT_FILE=/ca.crt -v "$SSL_CERT_FILE:/ca.crt:ro"); fi
