# Oracle 19c verification (`oracle-it`)

H2 `MODE=Oracle` runs every test in CI but does not lock rows like Oracle. The release evidence already includes a run on Oracle Free (`docs/execution/reports/oracle-it-evidence.txt`); a run on your own 19c is optional (T02b, post-install). Rerun after any change to task claiming, leases or migrations that touch locking or types.

No Oracle available? `scripts/oracle-it-local.sh` needs only Docker: it starts `gvenzl/oracle-free:23-slim-faststart` (random passwords, throwaway user `SMG_IT`), runs the command below, removes the container and exits with Maven's code. Oracle Free is 23ai, not 19c; 19c-incompatible syntax is already avoided (see the `CLAIM_SQL` comment in `TaskEngine`).

Otherwise use a throwaway schema: both runs execute `flyway clean` on it.

```bash
export SMG_ORACLE_URL=jdbc:oracle:thin:@//dbhost:1521/SMGPDB
export SMG_ORACLE_USER=SMG_IT
export SMG_ORACLE_PASSWORD=...        # never commit it or put it on the command line history
export SMG_ORACLE_ALLOW_CLEAN=true
```

One command runs both modules on Oracle:
- smg-db: migrations, constraints and `SKIP LOCKED`
- smg-app: 8 concurrent workers never claim the same task and lose none; leases, retries, pause and release; Qwen slot leases. Claim UPDATEs repeat the claimability predicate, so a stale candidate cannot double-claim

```bash
mvn -B -pl backend/smg-app -am test -Poracle-it
```

Windows (PowerShell): set the variables with `$env:SMG_ORACLE_URL="..."` and run the same `mvn` commands.

The profile fails fast if a variable is missing or `SMG_ORACLE_ALLOW_CLEAN` is not `true`. Expect `BUILD SUCCESS` with `Failures: 0, Errors: 0` for both modules; attach the output to the T02b evidence.
