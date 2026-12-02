-- T41 (CR-05, PR-F010, PR-F021, DRD §6.2): Sonar analyses are collected so that a fixed issue can be linked through
-- its closing analysis revision to the remediating merge request. SonarQube reports coverage per project only, so
-- per-developer coverage is a recorded limitation (DEVELOPER_COVERAGE), as are fixed issues without linked
-- remediation evidence (FIX_ATTRIBUTION); neither yields an observation.
ALTER TABLE source_object DROP CONSTRAINT ck_source_object_type;
ALTER TABLE source_object ADD CONSTRAINT ck_source_object_type CHECK (object_type IN
  ('MERGE_REQUEST', 'COMMIT', 'PIPELINE', 'SONAR_MEASURES', 'SONAR_ISSUE', 'SONAR_BRANCH', 'SONAR_PR', 'SONAR_ANALYSIS'));
ALTER TABLE sonar_coverage DROP CONSTRAINT ck_sonar_cov_evidence;
ALTER TABLE sonar_coverage ADD CONSTRAINT ck_sonar_cov_evidence CHECK (evidence IN ('MEASURES', 'ISSUES', 'BRANCHES',
  'PULL_REQUESTS', 'ANALYSES', 'DEVELOPER_COVERAGE', 'FIX_ATTRIBUTION'));
