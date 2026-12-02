-- R6 fixes. #4: a snapshot of a run that moved the canonical projection (org-wide under the ACTIVE config) is
-- canonical; progression shows that series by default. Snapshots stay insert-only: earlier rows keep 0 (no backfill).
ALTER TABLE assessment_snapshot ADD canonical NUMBER(1) DEFAULT 0 NOT NULL;
ALTER TABLE assessment_snapshot ADD CONSTRAINT ck_snapshot_canonical CHECK (canonical IN (0, 1));

-- #8: filing a human rating needs its own right; viewing results (VIEW_ASSESSMENTS) is read-only.
INSERT INTO app_permission (code, description) VALUES ('RATE_RESULTS', 'Record human ratings of competency results');
INSERT INTO app_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM app_role r, app_permission p
WHERE r.code IN ('SME_REVIEWER', 'OFFICIAL_RATING_APPROVER') AND p.code = 'RATE_RESULTS';

-- #10: rating actions have their own audit category.
ALTER TABLE audit_event DROP CONSTRAINT ck_audit_category;
ALTER TABLE audit_event ADD CONSTRAINT ck_audit_category CHECK (category IN ('SECURITY', 'CONFIG', 'JOB_CONTROL',
  'EXPORT', 'RATING'));
