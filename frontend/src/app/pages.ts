// UI-02..UI-17 (PRD §6); path is the lower-cased id.
export const pages = [
  ['UI-02', 'Management overview'],
  ['UI-03', 'Developer directory'],
  ['UI-04', 'Developer skill profile'],
  ['UI-05', 'Evidence explorer'],
  ['UI-06', 'Progression comparison'],
  ['UI-07', 'Team & project intelligence'],
  ['UI-08', 'Staffing/training insights'],
  ['UI-09', 'Assessment launch'],
  ['UI-10', 'Job operations'],
  ['UI-11', 'Source administration'],
  ['UI-12', 'Skills & role target administration'],
  ['UI-13', 'Methodology studio'],
  ['UI-14', 'AI/resource administration'],
  ['UI-15', 'Reports and exports'],
  ['UI-16', 'Users/roles/audit'],
  ['UI-17', 'Pilot validation workspace'],
].map(([id, title]) => ({ id, title, path: id.toLowerCase() }));
