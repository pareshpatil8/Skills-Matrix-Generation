# Runbook: OpenShift / x86 Linux CPU-only (PR-F045)

One image serves the API and the Angular UI. Oracle 19c, GitLab, SonarQube and primary Qwen are external. No GPU.

## Build
`mvn -Pwith-frontend -DskipTests package`, then `podman build -f deploy/openshift/Containerfile -t <registry>/smg/smg:<tag> backend/smg-app/target` and push. The image is UBI 9 OpenJDK 21 runtime, uid 185, no root. The root filesystem may be read-only: the app writes only to `/tmp` (emptyDir).

## Deploy
1. Edit `deploy/openshift/configmap.yaml` (DB URL, schema, allowed source hosts, Qwen URL, execution domain id) and the `images` entry in `kustomization.yaml`.
2. Create the Secret `smg-secrets` out of band from `secret.template.yaml` (DB users, Flyway user, `SMG_SECRET_KEY` base64 of 32 bytes, Qwen key, first-start admin). The template has no values and is not in the kustomization. Remove the bootstrap admin keys after first login.
3. `oc apply -k deploy/openshift`. The Route is edge TLS with http redirected, and `set-forwarded-headers: replace`, so the client IP and https scheme reach the app (the configmap sets `SERVER_FORWARD_HEADERS_STRATEGY=framework`, DEC-011).
4. `scripts/smoke/smoke.sh https://<route-host>` (PR-F045 evidence for T30).

## What is in the base
Deployment (2 replicas, restricted securityContext, startup, liveness and readiness probes on `/actuator/health/*`, requests 500m/1Gi, limits 2 CPU/2Gi, heap 70 percent of the limit), Service, Route, ConfigMap, NetworkPolicy (ingress from the router only; egress DNS plus TCP 443 and 1521), PodDisruptionBudget (minAvailable 1). CPU and memory are placeholders until the capacity tests.

## Upgrade, rollback, backup
Push a new tag and `oc rollout restart deploy/smg` (or change `newTag`). Flyway migrates on the first pod start (startupProbe allows 3 minutes); migrations are forward only, so rolling back across a migration needs the DBA's Oracle restore first. Oracle backup is the DBA's. Losing `SMG_SECRET_KEY` makes stored source credentials unreadable.

## Logs and troubleshooting
`oc logs deploy/smg` (ECS JSON, `requestId` per request). Pod not ready: look for fail-fast messages (missing variable, `SMG_SECRET_KEY`, empty allowed hosts, http Qwen URL). Webhook 403 "HTTPS is required": GitLab must call the https route URL.

## Not done here
- **Worker deployment**: the code can switch workers off (`smg.worker.enabled=false`) but cannot switch the web tier off, so a worker-only Deployment is future work. Both replicas run web and workers.
- Multi-replica behavior (scheduler ownership guard, DB task leases) is not load-tested in this sandbox.
- NetworkPolicy egress destinations must be narrowed to the real server CIDRs.
