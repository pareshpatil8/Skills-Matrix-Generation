# Runbook: Windows workstation (PR-F045, PR-N007)

Target: Windows 11, Core i5, 16 GB RAM, no GPU. Oracle 19c, GitLab, SonarQube and primary Qwen are external. The Angular UI is served by the same jar. Scheduling is best effort while the machine runs.

## Sizing assumption (not benchmarked)
16 GB total: about 2 GB JVM heap (`SMG_JVM_XMX=2g`, about 3 GB RSS with metaspace and threads), about 6 GB for the local quantized fallback runtime and its model, about 4 GB for Windows and the browser. Raise `SMG_JVM_XMX` only after the fallback benchmark shows headroom. Workers already pause above 85 percent CPU or heap (`smg.worker.cpu-max` and `heap-max`, AT-19).

## Prerequisites
Java 21 (JAVA_HOME set), the jar (`mvn -Pwith-frontend package` gives `backend/smg-app/target/smg-app-*.jar`), WinSW v2 x64 (download it and verify the published SHA-256), a PKCS12 keystore for HTTPS (the session cookie is Secure, so http cannot log in), and Oracle users from `backend/smg-db` README (owner and runtime).

## Install
Elevated PowerShell: `deploy\windows\install.ps1 -JarPath <jar> -WinSwPath <WinSW.exe>`. It checks Java 21, creates `C:\SMG\{app,bin,config,logs,tmp}`, writes `config\smg.env` from `smg.env.example` (readable by SYSTEM and Administrators only), registers the service `SMG`. Edit `smg.env` (replace every CHANGE_ME, never commit it), then `C:\SMG\bin\start.ps1`. The service XML holds no secrets. After the first login, delete the two `SMG_BOOTSTRAP_ADMIN_*` lines. Run `scripts\smoke\smoke.ps1 https://localhost:8443`.

## Upgrade
`install.ps1 -JarPath <new jar> -WinSwPath <WinSW.exe> -Upgrade` stops the service, keeps `smg-app.jar.prev`, starts the new jar. Flyway migrates on start (runtime user has no DDL, so `SMG_FLYWAY_*` must be set). Migrations are forward only: to roll back, restore the Oracle backup first, then the `.prev` jar.

## Backup
Oracle is external: the DBA backs up the schema (RPO and RTO are theirs). Locally keep `config\smg.env` and `smg.p12` in the team secret store. Losing `SMG_SECRET_KEY` makes stored source credentials unreadable (re-enter them).

## Logs
`C:\SMG\logs\smg-service.out.log` and `.err.log` (WinSW, rolled at 10 MB, 10 files). Output is ECS JSON with a `requestId` per request; quote it in tickets. Health: `/actuator/health/liveness` and `/readiness`.

## Troubleshooting
- Service stops at once: run `powershell -File C:\SMG\bin\run.ps1` in a console; startup fails fast on a missing variable, missing `SMG_SECRET_KEY`, empty `SMG_SOURCES_ALLOWED_HOSTS` or an `http://` Qwen URL.
- Login loops: the browser is on http, or a proxy is not sending `X-Forwarded-Proto`.
- Webhook delivery 403 "HTTPS is required": GitLab calls the http URL.
- Heavy swapping: lower `SMG_JVM_XMX` or the fallback model size.
- Stop is a process kill after 45 s: in-flight tasks are lease based and are re-claimed on start.
- Remove: `C:\SMG\bin\uninstall.ps1`.
