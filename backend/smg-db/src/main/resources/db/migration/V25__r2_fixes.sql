-- R2-fix (R2 findings #7, #8, #9, #10). Pre-release: a deployed link whose path matches no single discovered GitLab
-- project fails the NOT NULL step on purpose, so it is re-created by hand rather than silently dropped.

-- #8: a Sonar link resolves by the GitLab project row (keyed by GitLab's numeric id), so a rename keeps it. One link
-- per GitLab project and Sonar endpoint.
ALTER TABLE sonar_project_link ADD project_id NUMBER(19);
UPDATE sonar_project_link l SET project_id = (SELECT MIN(g.id) FROM gitlab_project g
  WHERE g.path_with_namespace = l.gitlab_project_ref HAVING COUNT(*) = 1);
ALTER TABLE sonar_project_link MODIFY project_id NOT NULL;
ALTER TABLE sonar_project_link ADD CONSTRAINT fk_sonar_link_project FOREIGN KEY (project_id) REFERENCES gitlab_project (id);
ALTER TABLE sonar_project_link DROP CONSTRAINT uq_sonar_link_ref;
ALTER TABLE sonar_project_link ADD CONSTRAINT uq_sonar_link_project UNIQUE (endpoint_id, project_id);
CREATE INDEX ix_sonar_link_project ON sonar_project_link (project_id);

-- #7: MISSING = the linked Sonar project was deleted or the token lost access (DRD §12). Its evidence stays, flagged.
ALTER TABLE sonar_project_link DROP CONSTRAINT ck_sonar_link_status;
ALTER TABLE sonar_project_link ADD CONSTRAINT ck_sonar_link_status CHECK (status IN ('ACTIVE', 'MISSING'));

-- #9: the raw webhook body is no longer kept; only the routing fields (event type, project id, object reference).
ALTER TABLE source_event DROP COLUMN payload_json;
ALTER TABLE source_event ADD object_ref VARCHAR2(128 CHAR);

-- #10: idempotency keys (and the body-hash fallback) are unique per endpoint, not globally.
ALTER TABLE source_event DROP CONSTRAINT uq_source_event_key;
ALTER TABLE source_event ADD CONSTRAINT uq_source_event_key UNIQUE (endpoint_id, idempotency_key);
