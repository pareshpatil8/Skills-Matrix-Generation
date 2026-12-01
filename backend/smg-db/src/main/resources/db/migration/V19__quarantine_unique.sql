-- R4-fix #6: one quarantined row per attempt and finding. The fingerprint is a SHA-256 of reason and finding JSON;
-- rows that predate it get a unique placeholder.
ALTER TABLE quarantined_finding ADD finding_fingerprint VARCHAR2(64 CHAR);
UPDATE quarantined_finding SET finding_fingerprint = 'legacy-' || id;
ALTER TABLE quarantined_finding MODIFY finding_fingerprint NOT NULL;
ALTER TABLE quarantined_finding ADD CONSTRAINT uq_quarantine_finding UNIQUE (attempt_id, finding_fingerprint);
