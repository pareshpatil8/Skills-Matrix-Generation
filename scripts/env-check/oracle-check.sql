-- Run as the intended application schema user:  sqlplus -L smg_user@//host:1521/service @oracle-check.sql
-- (sqlplus prompts for the password; never put it on the command line.) Output: env-results/oracle-check.txt
-- Needs only CREATE SESSION for parts 1-2; part 3 needs CREATE TABLE (private temporary table, 18c+). Untested here: no Oracle in the sandbox.
SET ECHO ON FEEDBACK ON LINESIZE 200 PAGESIZE 100 SERVEROUTPUT ON
SPOOL env-results/oracle-check.txt
-- 1. version (product_component_version is readable by every user)
SELECT product, version_full FROM product_component_version;
SELECT sys_context('USERENV','CON_NAME') con, sys_context('USERENV','SESSION_USER') usr FROM dual;
-- 2. privileges
SELECT * FROM session_privs ORDER BY 1;
SELECT * FROM session_roles ORDER BY 1;
SELECT tablespace_name, bytes, max_bytes FROM user_ts_quotas;
-- 3. SKIP LOCKED smoke (single session: proves syntax and privilege, not contention)
CREATE PRIVATE TEMPORARY TABLE ora$ptt_smg_probe (id NUMBER) ON COMMIT DROP DEFINITION;
INSERT INTO ora$ptt_smg_probe VALUES (1);
SELECT id FROM ora$ptt_smg_probe WHERE ROWNUM <= 1 FOR UPDATE SKIP LOCKED;
ROLLBACK;
SPOOL OFF
EXIT
