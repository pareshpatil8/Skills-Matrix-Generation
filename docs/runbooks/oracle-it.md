# Oracle 19c verification (`oracle-it`)

H2 `MODE=Oracle` runs every test in CI but does not lock rows like Oracle. Run this once in your environment (T02b), and again after any change to task claiming, leases or migrations that touch locking or types.

Use a throwaway schema: both runs execute `flyway clean` on it.

```bash
export SMG_ORACLE_URL=jdbc:oracle:thin:@//dbhost:1521/SMGPDB
export SMG_ORACLE_USER=SMG_IT
export SMG_ORACLE_PASSWORD=...        # never commit it or put it on the command line history
export SMG_ORACLE_ALLOW_CLEAN=true
```

One command runs both modules on Oracle:
- smg-db: migrations, constraints and `SKIP LOCKED`
- smg-app: 8 concurrent workers never claim the same task and lose none; leases, retries, pause and release

```bash
mvn -B -pl backend/smg-app -am test -Poracle-it
```

Windows (PowerShell): set the variables with `$env:SMG_ORACLE_URL="..."` and run the same `mvn` commands.

The profile fails fast if a variable is missing or `SMG_ORACLE_ALLOW_CLEAN` is not `true`. Expect `BUILD SUCCESS` with `Failures: 0, Errors: 0` for both modules; attach the output to the T02b evidence.
