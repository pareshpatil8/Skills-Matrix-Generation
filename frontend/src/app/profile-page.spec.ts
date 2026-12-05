import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from './app.routes';
import { SessionService } from './session';

const ROW = (o: Record<string, unknown> = {}, r: Record<string, unknown> = {}) => ({
  result: {
    scoreId: 21,
    competencyId: 31,
    competency: 'JAVA_CORE',
    evidenceState: 'VERIFIED',
    proficiency: 7.5,
    eci: 62,
    insufficientReason: null,
    experimental: false,
    asOf: '2026-03-04T10:00:00Z',
    ...r,
  },
  runId: 9,
  provisional: false,
  coverage: { tasks: 2, succeeded: 2, limitedSources: [] },
  sourceWatermark: '2026-03-01T00:00:00Z',
  ...o,
});
const COV = {
  identities: [
    { username: 'ada', status: 'ACTIVE' },
    { username: 'ada2', status: 'MERGED' },
  ],
  sourcesSeen: ['GITLAB', 'SONARQUBE'],
  coverageGaps: [],
  creditedContributions: 40,
  pendingContributions: 2,
};
const TAX = {
  model: {
    roleTargets: [
      { roleCode: 'SENIOR', competencyCode: 'JAVA_CORE', targetLevel: 8 },
      { roleCode: 'LEAD', competencyCode: 'JAVA_CORE', targetLevel: 9 },
      { roleCode: 'LEAD', competencyCode: 'SQL', targetLevel: 6 },
    ],
  },
};
const PAGE = (items: unknown[], total = items.length, page = 0) => ({
  items,
  total,
  page,
  size: 50,
});

async function open(url = '/ui-04?developerId=7') {
  TestBed.configureTestingModule({
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const me = TestBed.inject(SessionService).load();
  ctl
    .expectOne('/api/v1/auth/me')
    .flush({ username: 'u', displayName: 'U', permissions: ['VIEW_ASSESSMENTS'] });
  await me;
  const h = await RouterTestingHarness.create(url);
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
  const cells = (n: number) =>
    [...el().querySelectorAll('tbody tr')[n].children].map((c) =>
      c.textContent!.replace(/\s+/g, ' ').trim(),
    );
  return { h, ctl, el, flush, cells };
}

it('asks for a developer when none is chosen and loads nothing', async () => {
  const t = await open('/ui-04');
  t.ctl.verify();
  expect(t.el().querySelector('h1')!.textContent).toBe('Developer skill profile');
  expect(t.el().querySelector('aside[role=note]')!.textContent).toContain(
    'incomplete coverage, not low proficiency',
  );
  expect(t.el().querySelector('[role=status], [role=alert]')).toBeNull();
  expect(t.el().querySelector('p')!.textContent).toBe(
    'Choose a developer in the developer directory.',
  );
  expect(t.el().querySelector('p a')!.getAttribute('href')).toBe('/ui-03');
});

it('shows coverage and, per competency, proficiency, ECI, recency, targets, scope and labels', async () => {
  const t = await open();
  await t.flush('/api/v1/identity/developers/7/coverage', COV);
  await t.flush('/api/v1/taxonomy/active', TAX);
  await t.flush('/api/v1/developer-roles?developerId=7', [{ developerId: 7, roleCode: 'LEAD' }]);
  await t.flush(
    '/api/v1/profiles/current?developerId=7&page=0&size=50',
    PAGE([
      ROW(),
      ROW(
        {
          provisional: true,
          sourceWatermark: null,
          coverage: {
            tasks: 3,
            succeeded: 1,
            limitedSources: ['g/a MRS PARTIAL', 'g/b NOTES FAILED'],
          },
        },
        {
          scoreId: 22,
          competencyId: 32,
          competency: 'SQL',
          evidenceState: 'INSUFFICIENT',
          proficiency: null,
          eci: null,
          insufficientReason: 'TOO_FEW_SOURCES',
          experimental: true,
        },
      ),
      ROW({}, { scoreId: 23, competency: 'GO', evidenceState: 'UNVERIFIABLE', proficiency: null }),
    ]),
  );
  t.ctl.verify();
  expect(
    [...t.el().querySelectorAll('dt')].map(
      (d) => `${d.textContent}=${d.nextElementSibling!.textContent!.replace(/\s+/g, ' ').trim()}`,
    ),
  ).toEqual([
    'Role=LEAD',
    'Identities=ada (ACTIVE) ada2 (MERGED)',
    'Sources seen=GITLAB, SONARQUBE',
    'Coverage gaps=none',
    'Contributions=40 credited, 2 pending alias verification',
  ]);
  expect(t.cells(0).slice(0, 7)).toEqual([
    'JAVA_CORE',
    '7.5/10',
    '62',
    'Assessed 2026-03-04; source data to 2026-03-01',
    '9/10 (LEAD)',
    'Run #9: 2 of 2 tasks succeeded; limited sources: none',
    'Final',
  ]);
  expect(t.cells(1).slice(0, 7)).toEqual([
    'SQL',
    'No score (INSUFFICIENT): TOO_FEW_SOURCES',
    'n/a',
    'Assessed 2026-03-04; source data to unknown',
    '6/10 (LEAD)',
    'Run #9: 1 of 3 tasks succeeded; limited sources: g/a MRS PARTIAL, g/b NOTES FAILED',
    'Provisional, Experimental',
  ]);
  expect(t.cells(1).join(' ')).not.toContain('0/10');
  expect(t.cells(2)[1]).toBe('No score (UNVERIFIABLE): no reason recorded');
  expect(t.cells(2)[4]).toBe('none for LEAD');
  const links = [...t.el().querySelectorAll('tbody tr')[1].querySelectorAll('a')];
  expect(links.map((a) => [a.textContent!.trim(), a.getAttribute('href')])).toEqual([
    ['Evidence for SQL', '/ui-05?scoreId=22'],
    ['Progression of SQL', '/ui-06?developerId=7&competencyId=32'],
  ]);
});

it('shows targets as unavailable without an active taxonomy, an empty profile and pages', async () => {
  const t = await open();
  await t.flush('/api/v1/identity/developers/7/coverage', { ...COV, coverageGaps: ['g/a NOTES'] });
  await t.flush('/api/v1/taxonomy/active', null, { status: 404, statusText: 'x' });
  await t.flush('/api/v1/developer-roles?developerId=7', []);
  await t.flush('/api/v1/profiles/current?developerId=7&page=0&size=50', PAGE([], 120));
  expect(t.el().querySelector('[role=alert]')).toBeNull();
  expect(t.el().textContent).toContain('g/a NOTES');
  expect(t.el().querySelector('tbody')!.textContent!.trim()).toBe(
    'No published results for this developer.',
  );
  const nav = t.el().querySelector('nav[aria-label="Competency pages"]')!;
  expect(nav.textContent).toContain('Page 1 of 3');
  nav.querySelectorAll('button')[1].click();
  await t.flush('/api/v1/profiles/current?developerId=7&page=1&size=50', PAGE([ROW()], 120, 1));
  expect(t.cells(0)[4]).toBe('unavailable');
});

it('shows no role and no target when the developer has no current role', async () => {
  const t = await open();
  await t.flush('/api/v1/identity/developers/7/coverage', COV);
  await t.flush('/api/v1/taxonomy/active', TAX);
  await t.flush('/api/v1/developer-roles?developerId=7', []);
  await t.flush('/api/v1/profiles/current?developerId=7&page=0&size=50', PAGE([ROW()]));
  expect(t.el().querySelector('dd')!.textContent).toBe('No role assigned');
  expect(t.cells(0)[4]).toBe('No role assigned');
});

it('filters by the management filters, keeps them in the URL and shows a refusal inline', async () => {
  const t = await open('/ui-04?developerId=7&technologyId=3&eciMin=10');
  await t.flush('/api/v1/identity/developers/7/coverage', COV);
  await t.flush('/api/v1/taxonomy/active', TAX);
  await t.flush('/api/v1/developer-roles?developerId=7', []);
  await t.flush(
    '/api/v1/profiles/current?developerId=7&technologyId=3&eciMin=10&page=0&size=50',
    PAGE([ROW()]),
  );
  const input = (k: string) => t.el().querySelector<HTMLInputElement>(`#pf-${k}`)!;
  expect(input('technologyId').value).toBe('3');
  expect(input('eciMin').value).toBe('10');
  expect(input('teamId').value).toBe('');
  expect([...t.el().querySelectorAll('form label')].map((l) => l.textContent)).toEqual([
    'Technology ID',
    'Competency ID',
    'Project ID',
    'Team ID',
    'Assessed from',
    'Assessed to',
    'ECI at least',
    'ECI at most',
  ]);
  expect(
    [...t.el().querySelectorAll('form input')].map((i) => (i as HTMLInputElement).type),
  ).toEqual(['number', 'number', 'number', 'number', 'date', 'date', 'number', 'number']);
  input('technologyId').value = '';
  input('competencyId').value = '4';
  input('projectId').value = '5';
  input('asOfFrom').value = '2026-03-01';
  input('asOfTo').value = '2026-04-01';
  input('eciMax').value = '90';
  const submit = new Event('submit', { bubbles: true, cancelable: true });
  t.el().querySelector('form')!.dispatchEvent(submit);
  expect(submit.defaultPrevented).toBe(true);
  await t.flush(
    '/api/v1/profiles/current?developerId=7&competencyId=4&projectId=5&asOfFrom=2026-03-01&asOfTo=2026-04-01&eciMin=10&eciMax=90&page=0&size=50',
    { type: 'x', detail: 'Range start is after its end' },
    { status: 400, statusText: 'Bad Request' },
  );
  expect(TestBed.inject(Router).url).toBe(
    '/ui-04?developerId=7&competencyId=4&projectId=5&asOfFrom=2026-03-01&asOfTo=2026-04-01&eciMin=10&eciMax=90',
  );
  expect(t.el().querySelector('[role=alert]')!.textContent).toContain('Range start is after');
});
