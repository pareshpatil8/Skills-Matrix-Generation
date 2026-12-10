# SMG on Windows with Oracle: step-by-step, without environment variables

This guide runs the Skill Matrix Generator (SMG) on a Windows machine against an Oracle database, with every setting in one config file. No system or user environment variables are needed.

Before you start, note:
- Oracle 19c has not been tested. The automated tests ran on H2 (Oracle mode) and Oracle 23ai.
- The config-file approach below follows how the code reads its settings. It has not been run end to end yet.
- The repository has no least-privilege grant script yet. Step 1 gives a broader grant block to use for now.

## Step 0: Build the jar

On any machine with Java 21, Maven and Node.js, from the repository root:

```
mvn -B -Pwith-frontend -DskipTests package
```

Copy `backend/smg-app/target/smg-app-*.jar` to the Windows machine as `C:\SMG\app\smg-app.jar`, and create the folders `C:\SMG\config`, `C:\SMG\logs` and `C:\SMG\tmp`. The Windows machine needs Java 21.

## Step 1: Oracle users (DBA)

Create two users. The owner holds the tables and runs the migrations. The app connects as the runtime user.

```sql
CREATE USER smg_owner IDENTIFIED BY "<owner-password>" QUOTA UNLIMITED ON users;
GRANT CREATE SESSION, CREATE TABLE, CREATE SEQUENCE TO smg_owner;
CREATE USER smg_app IDENTIFIED BY "<app-password>";
GRANT CREATE SESSION TO smg_app;
```

Grants for the runtime user. Run this as `smg_owner` after the first start in step 3 has created the tables, and again after every upgrade that adds tables:

```sql
BEGIN
  FOR t IN (SELECT table_name FROM user_tables) LOOP
    EXECUTE IMMEDIATE 'GRANT SELECT, INSERT, UPDATE, DELETE ON ' || t.table_name || ' TO smg_app';
  END LOOP;
END;
/
```

This block grants more than the design intends. The design gives insert-only tables, such as `audit_event` and `export_audit`, only SELECT and INSERT. The app never updates or deletes those rows, so it still runs correctly.

## Step 2: Config file `C:\SMG\config\application-prod.properties`

Restrict the file's Windows permissions to the account that runs the app, because it holds passwords. Use forward slashes in paths.

```properties
# Oracle
SMG_DB_URL=jdbc:oracle:thin:@//<oracle-host>:1521/<service-name>
SMG_DB_USER=smg_app
SMG_DB_PASSWORD=<app-password>
SMG_DB_SCHEMA=SMG_OWNER
SMG_FLYWAY_USER=smg_owner
SMG_FLYWAY_PASSWORD=<owner-password>

# App
SMG_EXECUTION_DOMAIN_ID=smg-win-01
SMG_SOURCES_ALLOWED_HOSTS=<gitlab-host>,<sonar-host>
SMG_SECRET_KEY=<base64 of 32 random bytes, see below>
SMG_BOOTSTRAP_ADMIN_USERNAME=admin
SMG_BOOTSTRAP_ADMIN_PASSWORD=<strong password>

# Qwen (required in prod: the app does not start without it)
SMG_QWEN_BASE_URL=https://<qwen-host>/v1
SMG_QWEN_MODEL=qwen
SMG_QWEN_API_KEY=
# Only if your Qwen server is plain http:
#smg.ai.qwen.allow-plaintext-http=true

# Web: local-only access over http://localhost
server.port=8080
```

Notes:
- `SMG_SOURCES_ALLOWED_HOSTS` takes host names only, with no `https://`.
- Delete the two `SMG_BOOTSTRAP_ADMIN_*` lines after your first login.
- Keep a safe copy of `SMG_SECRET_KEY`. If you lose it, stored GitLab and SonarQube tokens can't be decrypted and must be re-entered.

Generate the secret key in PowerShell (no admin rights needed):

```
$b = New-Object byte[] 32; [System.Security.Cryptography.RNGCryptoServiceProvider]::new().GetBytes($b); [Convert]::ToBase64String($b)
```

### HTTPS, if other people open the app from their machines

The login cookie needs HTTPS. Plain http works only when you browse to `localhost` on the same machine. Create a keystore:

```
keytool -genkeypair -alias smg -keyalg RSA -keysize 3072 -validity 825 -storetype PKCS12 -keystore C:\SMG\config\smg.p12 -dname "CN=<this-pc-name>" -ext "SAN=dns:<this-pc-name>,dns:localhost"
```

Then replace `server.port=8080` with:

```properties
server.port=8443
server.ssl.key-store=C:/SMG/config/smg.p12
server.ssl.key-store-type=PKCS12
server.ssl.key-store-password=<keystore password>
```

## Step 3: Start the app

From a normal console:

```
cd C:\SMG
java -Xms512m -Xmx2g -XX:+ExitOnOutOfMemoryError -Djava.io.tmpdir=C:\SMG\tmp -Dfile.encoding=UTF-8 -jar app\smg-app.jar --spring.profiles.active=prod --spring.config.additional-location=file:C:/SMG/config/
```

On the first start, Flyway creates the tables as `smg_owner`. The app then connects as `smg_app` and may fail, because `smg_app` has no grants yet.

## Step 4: Grant, restart, sign in

1. The DBA runs the grant block from step 1.
2. Start the app again with the step 3 command.
3. Open `http://localhost:8080` in Chrome, Edge or Firefox; Safari does not keep the login cookie on plain http. With HTTPS, open `https://<this-pc-name>:8443`.
4. Sign in as `admin`, then remove the two `SMG_BOOTSTRAP_ADMIN_*` lines from the config file.

Health check: `http://localhost:8080/actuator/health/readiness` returns `UP`.

## Step 5: Add GitLab and SonarQube in the app

Open UI-11 Source administration (`/ui-11`). For each source, choose the kind, enter the base URL (`https://...`) and paste the token, then click Test connection.

- GitLab token: Reporter role or higher, scopes `read_api` and `read_repository`, with an expiry date. Supported GitLab versions: 16 to 19. Details: `docs/runbooks/gitlab.md`.
- SonarQube token: a user token from an account with Browse permission on the projects to assess. This permission is inferred from the APIs the app calls; it is not yet confirmed in a runbook.
- Each host must be listed in `SMG_SOURCES_ALLOWED_HOSTS`, or saving the source is rejected.

## Optional: start with Windows

The shipped service wrapper (`deploy\windows\install.ps1` with WinSW) needs admin rights to install. Its launcher `run.ps1` loads `C:\SMG\config\smg.env` into its own process only and sets no system variables. See `docs/runbooks/windows.md`.

Without admin rights, run the step 3 command in a console window or from a scheduled task under your own user.

## Troubleshooting

- Startup fails at once: read the first error in the console. A missing setting, a missing `SMG_SECRET_KEY`, an empty `SMG_SOURCES_ALLOWED_HOSTS` or an `http://` Qwen URL without the flag each stop startup.
- Login loops back to the sign-in page: you are on plain http from another machine. Use HTTPS (step 2).
- Errors such as `ORA-00942: table or view does not exist` after startup: the grant block (step 1) has not been run, or a new table needs it again.
