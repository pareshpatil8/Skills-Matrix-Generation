import { pages } from './pages';

it('lists UI-02..UI-17 with lower-cased paths', () => {
  expect(pages).toHaveLength(16);
  expect(pages[0]).toEqual({
    id: 'UI-02',
    title: 'Management overview',
    permission: ['VIEW_ASSESSMENTS'],
    path: 'ui-02',
  });
  expect(pages.map((p) => p.id)).toEqual(
    Array.from({ length: 16 }, (_, i) => `UI-${String(i + 2).padStart(2, '0')}`),
  );
  expect(pages.map((p) => p.title)).toEqual([
    'Management overview',
    'Developer directory',
    'Developer skill profile',
    'Evidence explorer',
    'Progression comparison',
    'Team & project intelligence',
    'Staffing/training insights',
    'Assessment launch',
    'Job operations',
    'Source administration',
    'Skills & role target administration',
    'Methodology studio',
    'AI/resource administration',
    'Reports and exports',
    'Users/roles/audit',
    'Pilot validation workspace',
  ]);
});

it('maps every page to a seeded permission code', () => {
  expect(pages.map((p) => p.permission)).toEqual([
    ...Array(7).fill(['VIEW_ASSESSMENTS']),
    ['RUN_ASSESSMENT'],
    ['CONTROL_JOBS'],
    ['MANAGE_SOURCES', 'VIEW_ASSESSMENTS'],
    ['MANAGE_TAXONOMY'],
    ['MANAGE_METHODOLOGY', 'APPROVE_METHODOLOGY'],
    ['MANAGE_AI_CONFIG'],
    ['EXPORT_REPORTS'],
    ['MANAGE_USERS', 'VIEW_AUDIT'],
    ['VIEW_ASSESSMENTS'],
  ]);
});
