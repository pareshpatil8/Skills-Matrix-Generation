# smg-db

Flyway migrations for SMG (`src/main/resources/db/migration`). Design and portability rules: `docs/design/data-model.md`.
No production Java: the module is SQL plus `MigrationTest`. New tables are added by their owning task as `V<n>__<task>_<what>.sql`; never edit an applied script.

## Tests
`mvn -B verify` (repo root or this module) runs `MigrationTest` on H2 2.x `MODE=Oracle`: clean migrate from empty, idempotent re-run + validate, exact V1 table set, PK/FK/unique/not-null/check rejections, `FOR UPDATE SKIP LOCKED`, and the audit grant model.

## Oracle verification profile `oracle-it`
Runs the same tests against real Oracle 19c. Off by default; Maven activates it only when `SMG_ORACLE_URL` is set, so default CI never runs it.

```bash
export SMG_ORACLE_URL=jdbc:oracle:thin:@//dbhost:1521/SMGPDB
export SMG_ORACLE_USER=SMG_IT          # a throwaway schema: the test runs flyway clean on it
export SMG_ORACLE_PASSWORD=...         # never commit it
export SMG_ORACLE_ALLOW_CLEAN=true     # explicit confirmation that the schema may be wiped
mvn -B -pl backend/smg-db verify
```
The test fails fast without `SMG_ORACLE_ALLOW_CLEAN=true`. Never point it at a schema holding real data. The grant test is skipped on Oracle (needs `CREATE USER`); verify grants with the runbook below. Run it in T02b (user environment) and after any migration change touching locking or types.

## Grants (append-only audit, least privilege)
Flyway runs as the schema owner. The application connects as a separate runtime user:
```sql
GRANT SELECT, INSERT ON smg_owner.audit_event TO smg_app;                     -- insert-only tables
GRANT SELECT, INSERT, UPDATE, DELETE ON smg_owner.app_user TO smg_app;        -- mutable tables, per data-model.md
```
The runtime user resolves tables via `ALTER SESSION SET CURRENT_SCHEMA = smg_owner` (connection init SQL, T04). Insert-only (class I) tables never get UPDATE/DELETE. T29 runbooks script the full grant list; T05 adds the application-level test.
