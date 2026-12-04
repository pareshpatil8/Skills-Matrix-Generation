import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from './app.routes';
import { SessionService } from './session';

const RUN = (o = {}) => ({
  id: 9,
  runType: 'BASELINE',
  scopeKey: 'sk1',
  executionState: 'SUCCEEDED',
  publicationState: 'FINALIZED',
  ...o,
});
const SNAP = (id: number) => ({
  id,
  runId: 9,
  methodologyId: 3,
  sourceCutoff: '2026-01-02T03:04:00Z',
  finalizedAt: '2026-02-03T04:05:00Z',
  coverage: { tasks: 4, succeeded: 3, limitedSources: ['g/a MRS PARTIAL', 'g/b NOTES FAILED'] },
});
const PAGE = (items: unknown[], total = items.length, page = 0) => ({
  items,
  total,
  page,
  size: 10,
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
  const h = await RouterTestingHarness.create('/ui-02');
  const el = () => h.routeNativeElement!;
  const flush = async (url: string, body: object | null) => {
    await vi.waitFor(() => ctl.expectOne((r) => r.urlWithParams === url).flush(body));
    await h.fixture.whenStable();
    h.detectChanges();
  };
  return { h, ctl, el, flush };
}
type T = Awaited<ReturnType<typeof open>>;

const INSIGHTS = (trend: unknown[] = []) => ({
  lowEciThreshold: 50,
  gaps: { met: 3, gap: 4, unknown: 5 },
  confidence: { scored: 10, lowEci: 2, unscored: 1 },
  trend,
});

async function base(t: T, runs: unknown[], trend: unknown[] = []) {
  await t.flush('/api/v1/overview/insights', INSIGHTS(trend));
  await t.flush('/api/v1/identity/developers', [{}, {}, {}]);
  await t.flush('/api/v1/teams', [{}, {}]);
  await t.flush('/api/v1/identity/coverage', {
    unattributableContributions: 5,
    unverifiedAliases: 6,
  });
  await t.flush('/api/v1/assessment-runs?size=1', {
    items: runs,
    total: runs.length,
    page: 0,
    size: 1,
  });
}
const dl = (t: T) =>
  [...t.el().querySelectorAll('dt')].map(
    (d) => `${d.textContent!.trim()}=${d.nextElementSibling!.textContent!.trim()}`,
  );

it('shows scope, coverage, a complete latest run and snapshots', async () => {
  const t = await open();
  expect(t.el().querySelector('[role=status]')!.textContent).toBe('Loading…');
  await base(
    t,
    [RUN({ executionState: 'QUEUED' })],
    [
      {
        snapshotId: 7,
        finalizedAt: '2026-02-03T04:05:00Z',
        methodologyId: 3,
        scored: 8,
        unscored: 2,
        lowEci: 1,
      },
    ],
  );
  await t.flush('/api/v1/assessment-runs/9', RUN());
  await t.flush('/api/v1/runs/9/status', { paused: false, tasks: { RUNNING: 1, SUCCEEDED: 2 } });
  await t.flush('/api/v1/snapshots?page=0&size=10', PAGE([SNAP(1)]));
  t.ctl.verify();
  expect(t.el().querySelector('h1')!.textContent).toBe('Management overview');
  expect(t.el().querySelector('[role=status]')).toBeNull();
  expect(t.el().querySelector('[role=alert]')).toBeNull();
  expect(dl(t)).toEqual([
    'Developers=3',
    'Teams=2',
    'Contributions not attributed to a developer=5',
    'Identity aliases awaiting verification=6',
    'Run=#9 BASELINE, scope sk1',
    'Status=Complete',
    'Execution=SUCCEEDED',
    'Publication=FINALIZED',
    'Tasks=RUNNING 1, SUCCEEDED 2',
  ]);
  const cells = [
    ...t.el().querySelectorAll('table')[1].querySelectorAll('tbody tr')[0].children,
  ].map((c) => c.textContent!.trim());
  expect(cells).toEqual([
    '#1',
    '#9',
    '2026-02-03 04:05',
    '2026-01-02 03:04',
    '#3',
    '3 of 4 tasks succeeded; limited sources: g/a MRS PARTIAL, g/b NOTES FAILED',
  ]);
  expect(t.el().querySelectorAll('caption')[1].textContent!.trim()).toBe('Latest snapshots');
  expect(t.el().querySelector('app-pager nav')).toBeNull();
  expect(
    [...t.el().querySelectorAll('li')].map((l) => l.textContent!.replace(/\s+/g, ' ').trim()),
  ).toEqual([
    'Role targets met: 3; below target: 4; no evidence yet: 5 (developer and target pairs)',
    'Results with a score: 10, of which low ECI (below 50): 2; without a score: 1',
  ]);
  const trend = [...t.el().querySelectorAll('table')[0].querySelectorAll('tbody tr')];
  expect(trend.map((r) => [...r.children].map((c) => c.textContent!.trim()))).toEqual([
    ['#7', '2026-02-03 04:05', '#3', '8', '1', '2'],
  ]);
  expect(t.el().querySelectorAll('table')[0].querySelector('caption')!.textContent).toContain(
    'Trend',
  );
});

it.each([
  ['PARTIALLY_PUBLISHED', 'Provisional: assessment incomplete'],
  ['UNPUBLISHED', 'Incomplete: not published'],
])('labels a %s run as incomplete (AT-15)', async (publicationState, label) => {
  const t = await open();
  await base(t, [RUN()]);
  await t.flush('/api/v1/assessment-runs/9', RUN({ executionState: 'RUNNING', publicationState }));
  await t.flush('/api/v1/runs/9/status', { paused: true, tasks: {} });
  await t.flush('/api/v1/snapshots?page=0&size=10', PAGE([]));
  expect(dl(t).slice(5)).toEqual([
    `Status=${label}`,
    'Execution=RUNNING (paused)',
    `Publication=${publicationState}`,
    'Tasks=none',
  ]);
  expect(t.el().querySelectorAll('tbody')[0].textContent!.trim()).toBe(
    'No canonical snapshots yet.',
  );
  expect(t.el().querySelectorAll('tbody')[1].textContent!.trim()).toBe('No snapshots yet.');
});

it('says when there is no run and asks for nothing more', async () => {
  const t = await open();
  await base(t, []);
  await t.flush('/api/v1/snapshots?page=0&size=10', PAGE([]));
  t.ctl.verify();
  expect(t.el().textContent).toContain('No assessment run yet.');
  expect(t.el().querySelector('[role=alert]')).toBeNull();
  expect(dl(t)).toHaveLength(4);
});

it('pages through snapshots', async () => {
  const t = await open();
  await base(t, []);
  await t.flush('/api/v1/snapshots?page=0&size=10', PAGE([SNAP(1)], 25));
  const nav = () => t.el().querySelector('nav[aria-label="Snapshot pages"]')!;
  const buttons = () => [...nav().querySelectorAll('button')];
  expect(nav().textContent).toContain('Page 1 of 3');
  expect(buttons()[0].disabled).toBe(true);
  expect(buttons()[1].disabled).toBe(false);
  buttons()[1].click();
  await t.flush('/api/v1/snapshots?page=1&size=10', PAGE([SNAP(2)], 25, 1));
  expect(nav().textContent).toContain('Page 2 of 3');
  expect(buttons()[0].disabled).toBe(false);
  expect(t.el().querySelectorAll('tbody')[1].querySelector('th')!.textContent).toBe('#2');
  buttons()[1].click();
  await t.flush('/api/v1/snapshots?page=2&size=10', PAGE([SNAP(3)], 25, 2));
  expect(buttons()[1].disabled).toBe(true);
  buttons()[0].click();
  await t.flush('/api/v1/snapshots?page=1&size=10', PAGE([SNAP(2)], 25, 1));
  expect(nav().textContent).toContain('Page 2 of 3');
});
