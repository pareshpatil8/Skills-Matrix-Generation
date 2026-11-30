-- T05: permission catalog and persona roles (PRD §3, PR-F037/F048). Rights are independent: only
-- MANAGEMENT_VIEWER grants VIEW_ASSESSMENTS, no role implies another. Users combine roles.
INSERT INTO app_permission (code, description) VALUES ('VIEW_ASSESSMENTS', 'View all developer assessments and reports');
INSERT INTO app_permission (code, description) VALUES ('RUN_ASSESSMENT', 'Start assessment runs');
INSERT INTO app_permission (code, description) VALUES ('CONTROL_JOBS', 'Pause, resume, cancel, retry and reprioritise jobs');
INSERT INTO app_permission (code, description) VALUES ('MANAGE_SOURCES', 'Manage GitLab/SonarQube endpoints and credentials');
INSERT INTO app_permission (code, description) VALUES ('MANAGE_TAXONOMY', 'Maintain the skill taxonomy');
INSERT INTO app_permission (code, description) VALUES ('MANAGE_METHODOLOGY', 'Draft methodology versions, rules and caps');
INSERT INTO app_permission (code, description) VALUES ('APPROVE_METHODOLOGY', 'Approve and activate methodology versions');
INSERT INTO app_permission (code, description) VALUES ('APPROVE_OFFICIAL_RATING', 'Approve official ratings');
INSERT INTO app_permission (code, description) VALUES ('EXPORT_REPORTS', 'Export reports');
INSERT INTO app_permission (code, description) VALUES ('MANAGE_USERS', 'Manage users and role grants');
INSERT INTO app_permission (code, description) VALUES ('VIEW_AUDIT', 'View the audit log');
INSERT INTO app_permission (code, description) VALUES ('MANAGE_AI_CONFIG', 'Manage the Qwen/AI endpoint configuration');

INSERT INTO app_role (code, name) VALUES ('MANAGEMENT_VIEWER', 'Engineering management viewer');
INSERT INTO app_role (code, name) VALUES ('REPORT_EXPORTER', 'Report exporter');
INSERT INTO app_role (code, name) VALUES ('ASSESSMENT_OPERATOR', 'Assessment operator');
INSERT INTO app_role (code, name) VALUES ('METHODOLOGY_ADMIN', 'Skills methodology administrator');
INSERT INTO app_role (code, name) VALUES ('INTEGRATION_ADMIN', 'Source integration administrator');
INSERT INTO app_role (code, name) VALUES ('SME_REVIEWER', 'Reviewer / SME');
INSERT INTO app_role (code, name) VALUES ('OFFICIAL_RATING_APPROVER', 'Official-rating approver');
INSERT INTO app_role (code, name) VALUES ('SECURITY_ADMIN', 'Auditor / security administrator');

INSERT INTO app_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM app_role r, app_permission p
WHERE (r.code = 'MANAGEMENT_VIEWER' AND p.code = 'VIEW_ASSESSMENTS')
   OR (r.code = 'REPORT_EXPORTER' AND p.code = 'EXPORT_REPORTS')
   OR (r.code = 'ASSESSMENT_OPERATOR' AND p.code IN ('RUN_ASSESSMENT', 'CONTROL_JOBS'))
   OR (r.code = 'METHODOLOGY_ADMIN' AND p.code IN ('MANAGE_TAXONOMY', 'MANAGE_METHODOLOGY'))
   OR (r.code = 'INTEGRATION_ADMIN' AND p.code IN ('MANAGE_SOURCES', 'MANAGE_AI_CONFIG'))
   OR (r.code = 'SME_REVIEWER' AND p.code IN ('APPROVE_METHODOLOGY', 'MANAGE_TAXONOMY'))
   OR (r.code = 'OFFICIAL_RATING_APPROVER' AND p.code = 'APPROVE_OFFICIAL_RATING')
   OR (r.code = 'SECURITY_ADMIN' AND p.code IN ('MANAGE_USERS', 'VIEW_AUDIT'));
