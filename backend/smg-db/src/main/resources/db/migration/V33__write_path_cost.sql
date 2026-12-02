-- T46 (R6 #9): write-path cost.
-- Issue revisions SonarEvidence has classified (a revision's payload never changes): each pass reads the CLOB of new
-- revisions only. fixed = the payload resolves the issue FIXED.
CREATE TABLE sonar_issue_scan (
  version_id NUMBER(19) NOT NULL,
  fixed      NUMBER(1) NOT NULL,
  CONSTRAINT pk_sonar_issue_scan PRIMARY KEY (version_id),
  CONSTRAINT fk_sonar_issue_scan_version FOREIGN KEY (version_id) REFERENCES source_object_version (id),
  CONSTRAINT ck_sonar_issue_scan_fixed CHECK (fixed IN (0, 1))
);

-- The newest score of each pair in a scope, read by every SCORE task to keep unchanged pairs.
CREATE INDEX ix_score_scope_pair ON competency_score (scope_key, developer_id, competency_id);
