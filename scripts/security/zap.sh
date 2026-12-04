#!/usr/bin/env bash
# ZAP baseline (passive + spider, unauthenticated) against the packaged jar started with the dev profile on a throwaway H2 home.
# Needs docker, mvn, node 22. Alerts are printed by risk; with -I the run never fails on them, so triage them from $OUT/zap/zap.json.
source "$(dirname "$0")/common.sh"
port="${ZAP_APP_PORT:-18080}"
work="$(mktemp -d)"; app_pid=""
trap '[ -n "$app_pid" ] && kill "$app_pid" 2>/dev/null; rm -rf "$work"' EXIT
# Build in a copy: the SPA build runs `npm ci`, which must not touch the checkout's node_modules.
tar --exclude=target --exclude=node_modules --exclude=.worktrees --exclude=.git -C "$ROOT" -cf - . | tar -xf - -C "$work"
(cd "$work" && mvn -q -B -pl backend/smg-app -am package -Pwith-frontend -DskipTests -Djacoco.skip=true -Dpit.skip=true)
# One-off admin credentials exist only in this process environment; they are never printed or written.
SMG_BOOTSTRAP_ADMIN_USERNAME=zapadmin SMG_BOOTSTRAP_ADMIN_PASSWORD="$(head -c 18 /dev/urandom | base64 | tr -d '/+=')Aa1!" \
  java -Duser.home="$work" -jar "$work"/backend/smg-app/target/smg-app-*-SNAPSHOT.jar \
  --spring.profiles.active=dev --server.port="$port" > "$OUT/app.log" 2>&1 &
app_pid=$!
for _ in $(seq 60); do
  curl -fs --noproxy '*' "http://localhost:$port/actuator/health" >/dev/null 2>&1 && break; sleep 2
done
curl -fs --noproxy '*' "http://localhost:$port/actuator/health" >/dev/null || { echo "app did not start, see $OUT/app.log" >&2; exit 1; }
mkdir -p "$OUT/zap"; chmod 777 "$OUT/zap"
# Linux: --network host reaches the app; on Docker Desktop use ZAP_TARGET=http://host.docker.internal:$port instead.
docker run --rm --network host -v "$OUT/zap:/zap/wrk:rw" zaproxy/zap-stable \
  zap-baseline.py -t "${ZAP_TARGET:-http://localhost:$port}" -J zap.json -r zap.html -I -m 2
python3 -I - "$OUT/zap/zap.json" <<'P'
import json, sys
for s in json.load(open(sys.argv[1]))["site"]:
    for a in s["alerts"]:
        print(a["riskdesc"], "-", a["name"], f'({a["count"]} instances)')
P
