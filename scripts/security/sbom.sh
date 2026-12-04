#!/usr/bin/env bash
# CycloneDX SBOMs: Maven (runtime scope, all modules) and npm (whole lockfile; `npm sbom --omit=dev` wrongly drops @angular/core).
source "$(dirname "$0")/common.sh"
cd "$ROOT"
mvn -q -B org.cyclonedx:cyclonedx-maven-plugin:2.9.1:makeAggregateBom -DoutputFormat=json -DoutputName=bom \
  -DincludeTestScope=false -DincludeProvidedScope=false -DskipTests
cp target/bom.json "$OUT/sbom-maven.json"
# Built from the lockfile alone, so it does not depend on the checkout's node_modules.
(cd frontend && npm sbom --sbom-format cyclonedx --package-lock-only > "$OUT/sbom-npm.json")
echo "SBOMs: $OUT/sbom-maven.json $OUT/sbom-npm.json"
