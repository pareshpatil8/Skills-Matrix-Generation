#!/usr/bin/env bash
# CVE check of both SBOMs with Trivy (DB from mirror.gcr.io; override with TRIVY_DB_REPOSITORY) plus npm audit.
# Exit 1 on any HIGH/CRITICAL. Run sbom.sh first.
source "$(dirname "$0")/common.sh"
cache="${TRIVY_CACHE:-$OUT/trivy-cache}"; mkdir -p "$cache"
repo="${TRIVY_DB_REPOSITORY:-mirror.gcr.io/aquasec/trivy-db:2}"
rc=0
for n in maven npm; do
  docker run --rm "${DOCKER_NET[@]}" -v "$cache:/root/.cache/trivy" -v "$OUT:/out" aquasec/trivy:latest sbom \
    --db-repository "$repo" --skip-java-db-update --severity LOW,MEDIUM,HIGH,CRITICAL --format json \
    -o "/out/cve-$n.json" "/out/sbom-$n.json" >/dev/null || rc=1
  python3 -I - "$OUT/cve-$n.json" "$n" <<'P' || rc=1
import json, sys, collections
d = json.load(open(sys.argv[1])); c = collections.Counter(); bad = []
for r in d.get("Results", []):
    for v in r.get("Vulnerabilities") or []:
        c[v["Severity"]] += 1
        if v["Severity"] in ("HIGH", "CRITICAL"):
            bad.append(f'  {v["Severity"]} {v["VulnerabilityID"]} {v["PkgName"]}@{v["InstalledVersion"]} fixed={v.get("FixedVersion", "-")}')
print(sys.argv[2], dict(c)); print("\n".join(bad)); sys.exit(1 if bad else 0)
P
done
(cd "$ROOT/frontend" && npm audit --audit-level=high) || rc=1
exit $rc
