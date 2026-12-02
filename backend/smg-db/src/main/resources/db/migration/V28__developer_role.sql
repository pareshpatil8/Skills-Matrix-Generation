-- T27: effective-dated developer role (PR-F033). role_code matches role_target.role_code (not unique there, so no FK;
-- the service checks it against the ACTIVE taxonomy). valid_to is exclusive, NULL = open-ended; periods never overlap
-- (the service ends the open period under a developer row lock).
CREATE TABLE developer_role (
  developer_id NUMBER(19) NOT NULL,
  role_code    VARCHAR2(64 CHAR) NOT NULL,
  valid_from   DATE NOT NULL,
  valid_to     DATE,
  CONSTRAINT pk_developer_role PRIMARY KEY (developer_id, valid_from),
  CONSTRAINT fk_developer_role_developer FOREIGN KEY (developer_id) REFERENCES developer (id),
  CONSTRAINT ck_developer_role_period CHECK (valid_to IS NULL OR valid_to > valid_from)
);

-- Existing keys serve the reads: pk_team_member (team_id first), uq_role_target (version, role), ix_ccp_developer.
