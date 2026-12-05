import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from './app.routes';
import { SessionService } from './session';

const CELL = (o: Record<string, unknown> = {}) => ({
  competencyId: 1,
  scoreId: 9,
  proficiency: 6,
  eci: 80,
  evidenceState: 'VERIFIED',
  lowEci: false,
  methodologyId: 3,
  scopeKey: 'org',
  asOf: '2026-05-01T10:00:00Z',
  ...o,
});
const COL = (o: Record<string, unknown> = {}) => ({
  competencyId: 1,
  code: 'JAVA',
  denominator: 3,
  scored: 2,
  missingEvidence: 1,
  lowEci: 0,
  mixed: false,
  mean: 5,
  ...o,
});
const PAGE = (items: unknown[], total = items.length, page = 0) => ({
  items,
  total,
  page,
  size: 50,
});
const HEAT = (rows: unknown[], total = rows.length, page = 0) => ({
  asOf: '2026-06-01',
  lowEciThreshold: 60,
  competencies: [
    COL(),
    COL({ competencyId: 2, code: 'SQL', scored: 1, missingEvidence: 2, lowEci: 1, mean: 7 }),
    COL({ competencyId: 3, code: 'GO', mixed: true, mean: null }),
    COL({ competencyId: 4, code: 'KAFKA', scored: 0, missingEvidence: 3, mean: null }),
  ],
  developers: PAGE(rows, total, page),
});
const GAPS = (developers: unknown[], total = developers.length, page = 0) => ({
  asOf: '2026-06-01',
  lowEciThreshold: 70,
  developers: PAGE(developers, total, page),
  priorities: [],
  unknowns: [],
});

async function open() {
  TestBed.configureTestingModule({
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const me = TestBed.inject(SessionService).load();
  ctl
    .expectOne('/api/v1/auth/me')
    .flush({ username: 'u', displayName: 'U', permissions: ['VIEW_ASSESSMENTS'] });
  await me;
  const h = await RouterTestingHarness.create('/ui-07');
  const el = () => h.routeNativeElement!;
  const flush = async (
    u: string,
    body: object | null,
    opts?: { status: number; statusText: string },
  ) => {
    await vi.waitFor(() => ctl.expectOne((r) => r.urlWithParams === u).flush(body, opts));
    await h.fixture.whenStable();
    h.detectChanges();
  };
  const choose = async (v: string) => {
    const s = el().querySelector<HTMLSelectElement>('#ti-team')!;
    s.value = v;
    s.dispatchEvent(new Event('change'));
    await h.fixture.whenStable();
    h.detectChanges();
  };
  const rows = (table: number, part = 'tbody') =>
    [...el().querySelectorAll('table')[table].querySelectorAll(`${part} tr`)].map((r) =>
      [...r.children].map((c) => c.textContent!.replace(/\s+/g, ' ').trim()),
    );
  expect(el().querySelectorAll('option')).toHaveLength(1);
  await flush('/api/v1/teams', [
    { id: 4, name: 'Core' },
    { id: 5, name: 'Edge' },
  ]);
  return { h, ctl, el, flush, choose, rows };
}

it('asks for a team and loads nothing else until one is chosen', async () => {
  const t = await open();
  t.ctl.verify();
  expect(t.el().querySelector('h1')!.textContent).toBe('Team & project intelligence');
  expect(t.el().querySelector('label[for=ti-team]')!.textContent).toBe('Team');
  expect([...t.el().querySelectorAll('option')].map((o) => [o.value, o.textContent])).toEqual([
    ['', 'Choose a team'],
    ['4', 'Core'],
    ['5', 'Edge'],
  ]);
  expect(t.el().querySelector('table')).toBeNull();
});

it('shows the heatmap with text-and-pattern cells and separate cohorts, and role gaps', async () => {
  const t = await open();
  await t.choose('4');
  await t.flush(
    '/api/v1/teams/4/heatmap?page=0&size=50',
    HEAT([
      {
        developerId: 1,
        displayName: 'Ada',
        roleCode: 'SENIOR',
        cells: [
          CELL(),
          CELL({ competencyId: 2, proficiency: 7, eci: 40, lowEci: true }),
          CELL({ competencyId: 3, proficiency: null, evidenceState: 'INSUFFICIENT' }),
          CELL({ competencyId: 4, proficiency: 3, eci: null, lowEci: true }),
        ],
      },
      {
        developerId: 2,
        displayName: 'Bob',
        roleCode: null,
        cells: [CELL({ proficiency: null, scoreId: null, eci: null, evidenceState: 'MISSING' })],
      },
    ]),
  );
  await t.flush(
    '/api/v1/role-gaps?teamId=4&page=0&size=50',
    GAPS([
      {
        developerId: 1,
        displayName: 'Ada',
        roleCode: 'SENIOR',
        gaps: [
          { competencyId: 1, competency: 'JAVA', target: 8, status: 'GAP', gap: 2, result: CELL() },
          {
            competencyId: 3,
            competency: 'GO',
            target: 5,
            status: 'UNKNOWN',
            gap: null,
            result: CELL({ proficiency: null, evidenceState: 'INSUFFICIENT' }),
          },
          {
            competencyId: 2,
            competency: 'SQL',
            target: 4,
            status: 'MET',
            gap: -3,
            result: CELL({ eci: 30, lowEci: true }),
          },
          {
            competencyId: 4,
            competency: 'KAFKA',
            target: 3,
            status: 'UNKNOWN',
            gap: null,
            result: CELL({
              competencyId: 4,
              scoreId: null,
              proficiency: null,
              eci: null,
              evidenceState: 'MISSING',
              methodologyId: null,
              scopeKey: null,
              asOf: null,
            }),
          },
        ],
      },
      { developerId: 2, displayName: 'Bob', roleCode: null, gaps: [] },
      { developerId: 3, displayName: 'Cy', roleCode: 'LEAD', gaps: [] },
    ]),
  );
  t.ctl.verify();
  expect(t.el().textContent!.replace(/\s+/g, ' ')).toContain(
    'Current members on 2026-06-01. ■ scored, ▨ scored with low current ECI (below 60; verify)',
  );
  expect(t.el().querySelector('caption')!.textContent!.trim()).toBe(
    'Heatmap: developers by competency',
  );
  expect(t.rows(0, 'thead')).toEqual([['Developer', 'JAVA', 'SQL', 'GO', 'KAFKA']]);
  expect(
    [...t.el().querySelectorAll('table')[0].querySelectorAll('th')].map((x) =>
      x.getAttribute('scope'),
    ),
  ).toEqual(['col', 'col', 'col', 'col', 'col', 'row', 'row', 'row', 'row', 'row', 'row']);
  expect(t.rows(0)).toEqual([
    [
      'Ada (SENIOR)',
      '■ 6/10, ECI 80',
      '▨ 7/10, ECI 40, low ECI (< 60)',
      '□ No score (INSUFFICIENT)',
      '▨ 3/10, ECI n/a, low ECI (< 60)',
    ],
    ['Bob (no role)', '□ No score (MISSING)'],
  ]);
  expect(t.rows(0, 'tfoot')).toEqual([
    ['Scored of members', '2 of 3', '1 of 3', '2 of 3', '0 of 3'],
    ['No score or missing evidence', '1', '2', '1', '3'],
    ['Low-ECI cohort (ECI < 60)', '0', '1', '0', '0'],
    ['Mean of scored', '5/10', '7/10', 'Not averaged: mixed methodologies or scopes', 'n/a'],
  ]);
  expect(t.rows(1)).toEqual([
    [
      'Ada',
      'SENIOR',
      'JAVA',
      '8/10',
      '■ 6/10, ECI 80',
      '2 below target',
      'Methodology version 3, scope org, as of 2026-05-01',
    ],
    [
      'Ada',
      'SENIOR',
      'GO',
      '5/10',
      '□ No score (INSUFFICIENT)',
      'Unknown: not enough evidence (not a gap)',
      'Methodology version 3, scope org, as of 2026-05-01',
    ],
    [
      'Ada',
      'SENIOR',
      'SQL',
      '4/10',
      '▨ 6/10, ECI 30, low ECI (< 70)',
      'Target met',
      'Methodology version 3, scope org, as of 2026-05-01',
    ],
    [
      'Ada',
      'SENIOR',
      'KAFKA',
      '3/10',
      '□ No score (MISSING)',
      'Unknown: not enough evidence (not a gap)',
      'No result',
    ],
    ['Bob', 'No role assigned: no targets'],
    ['Cy', 'No targets for LEAD'],
  ]);
  expect(t.el().querySelector('nav')).toBeNull();
});

it('shows empty states, pages both tables independently and clears on "Choose a team"', async () => {
  const t = await open();
  await t.choose('5');
  await t.flush('/api/v1/teams/5/heatmap?page=0&size=50', HEAT([], 120));
  await t.flush('/api/v1/role-gaps?teamId=5&page=0&size=50', GAPS([], 60));
  expect(t.rows(0)).toEqual([['No current members.']]);
  expect(t.el().querySelector('tbody td')!.getAttribute('colspan')).toBe('5');
  expect(t.rows(1)).toEqual([['No current members.']]);
  const heatNav = t.el().querySelector('nav[aria-label="Heatmap pages"]')!;
  expect(heatNav.textContent).toContain('Page 1 of 3');
  heatNav.querySelectorAll('button')[1].click();
  await t.flush('/api/v1/teams/5/heatmap?page=1&size=50', HEAT([], 120, 1));
  const gapNav = t.el().querySelector('nav[aria-label="Role gap pages"]')!;
  gapNav.querySelectorAll('button')[1].click();
  await t.flush('/api/v1/role-gaps?teamId=5&page=1&size=50', GAPS([], 60, 1));
  t.ctl.verify();
  expect(t.el().querySelector('nav[aria-label="Heatmap pages"]')!.textContent).toContain(
    'Page 2 of 3',
  );
  await t.choose('');
  t.ctl.verify();
  expect(t.el().querySelector('table')).toBeNull();
});

it('reports a failed load', async () => {
  const t = await open();
  await t.choose('4');
  await t.flush('/api/v1/teams/4/heatmap?page=0&size=50', null, { status: 500, statusText: 'x' });
  await t.flush('/api/v1/role-gaps?teamId=4&page=0&size=50', GAPS([]));
  expect(t.el().querySelector('[role=alert]')!.textContent).toContain('Could not load the data');
});
