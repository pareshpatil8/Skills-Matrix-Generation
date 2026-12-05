// UI-02..UI-17 (PRD §6); path is the lower-cased id; permission lists the codes (any one opens it).
export const pages = (
  [
    ['UI-02', 'Management overview', ['VIEW_ASSESSMENTS']],
    ['UI-03', 'Developer directory', ['VIEW_ASSESSMENTS']],
    ['UI-04', 'Developer skill profile', ['VIEW_ASSESSMENTS']],
    ['UI-05', 'Evidence explorer', ['VIEW_ASSESSMENTS']],
    ['UI-06', 'Progression comparison', ['VIEW_ASSESSMENTS']],
    ['UI-07', 'Team & project intelligence', ['VIEW_ASSESSMENTS']],
    ['UI-08', 'Staffing/training insights', ['VIEW_ASSESSMENTS']],
    ['UI-09', 'Assessment launch', ['RUN_ASSESSMENT']],
    ['UI-10', 'Job operations', ['CONTROL_JOBS']],
    ['UI-11', 'Source administration', ['MANAGE_SOURCES', 'VIEW_ASSESSMENTS']],
    ['UI-12', 'Skills & role target administration', ['MANAGE_TAXONOMY']],
    // Approvers open UI-13 to decide on PENDING versions.
    ['UI-13', 'Methodology studio', ['MANAGE_METHODOLOGY', 'APPROVE_METHODOLOGY']],
    ['UI-14', 'AI/resource administration', ['MANAGE_AI_CONFIG']],
    ['UI-15', 'Reports and exports', ['EXPORT_REPORTS']],
    ['UI-16', 'Users/roles/audit', ['MANAGE_USERS', 'VIEW_AUDIT']],
    ['UI-17', 'Pilot validation workspace', ['VIEW_ASSESSMENTS']],
  ] as [string, string, string[]][]
).map(([id, title, permission]) => ({ id, title, permission, path: id.toLowerCase() }));
