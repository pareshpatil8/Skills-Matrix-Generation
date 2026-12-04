#!/usr/bin/env bash
# Runs the oracle-it suite against a throwaway Oracle Free container (docs/runbooks/oracle-it.md).
# Exit code = Maven's. Env: ORACLE_IMAGE, ORACLE_CPUS (default 2).
set -uo pipefail
cd "$(dirname "$0")/.."
IMAGE="${ORACLE_IMAGE:-gvenzl/oracle-free:23-slim-faststart}"
NAME="smg-oracle-it-$$"
SYS_PW="$(head -c 24 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 20)A1"
APP_PW="$(head -c 24 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 20)A1"
trap 'docker rm -f "$NAME" >/dev/null 2>&1' EXIT

docker run -d --name "$NAME" --cpus "${ORACLE_CPUS:-2}" -p 127.0.0.1::1521 \
  -e ORACLE_PASSWORD="$SYS_PW" -e APP_USER=SMG_IT -e APP_USER_PASSWORD="$APP_PW" "$IMAGE" >/dev/null || exit 1

for _ in $(seq 1 90); do # up to 15 min
  docker logs "$NAME" 2>&1 | grep "DATABASE IS READY TO USE" >/dev/null && break
  [ "$(docker inspect -f '{{.State.Running}}' "$NAME")" = true ] || { docker logs "$NAME" | tail -20; exit 1; }
  sleep 10
done
docker logs "$NAME" 2>&1 | grep "DATABASE IS READY TO USE" >/dev/null || { echo "Oracle not ready in time" >&2; exit 1; }

PORT="$(docker port "$NAME" 1521/tcp | head -1 | sed 's/.*://')"
export SMG_ORACLE_URL="jdbc:oracle:thin:@//127.0.0.1:$PORT/FREEPDB1"
export SMG_ORACLE_USER=SMG_IT SMG_ORACLE_PASSWORD="$APP_PW" SMG_ORACLE_ALLOW_CLEAN=true
mvn -B -pl backend/smg-app -am test -Poracle-it -Djacoco.skip=true
