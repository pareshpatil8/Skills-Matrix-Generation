import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from './app.routes';
import { SessionService } from './session';

const POINT = (o = {}) => ({
  snapshotId: 1,
  runId: 9,
  finalizedAt: '2026-01-05T00:00:00Z',
  provisional: false,
  scoreId: 21,
  evidenceState: 'INSUFFICIENT',
  proficiency: null,
  eci: null,
  insufficientReason: 'TOO_FEW_SOURCES',
  methodologyId: 3,
  changes: [],
  methodologyBreaks: [],
  ...o,
});
const PAGE = (items: unknown[], total = items.length, page = 0) => ({
  items,
  total,
  page,
  size: 20,
});
const URL0 = '/api/v1/developers/7/progression?competencyId=31&page=0&size=20';

async function open(url = '/ui-06?developerId=7&competencyId=31') {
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
  const flush = async (u: string, body: object | null) => {
    await vi.waitFor(() => ctl.expectOne((r) => r.urlWithParams === u).flush(body));
    await h.fixture.whenStable();
    h.detectChanges();
  };
  const text = (e: Element) => e.textContent!.replace(/\s+/g, ' ').trim();
  const rows = () => [...el().querySelectorAll('tbody tr')].map((r) => [...r.children].map(text));
  return { h, ctl, el, flush, text, rows };
}

it.each(['/ui-06', '/ui-06?developerId=7', '/ui-06?competencyId=31'])(
  'asks for a developer and competency at %s and loads nothing',
  async (url) => {
    const t = await open(url);
    t.ctl.verify();
    expect(t.el().querySelector('h1')!.textContent).toBe('Progression comparison');
    expect(t.el().querySelector('[role=status], [role=alert]')).toBeNull();
    expect(t.text(t.el().querySelector('p')!)).toBe(
      "Open progression from a developer's skill profile.",
    );
  },
);

it('compares before and after with change reasons and methodology boundaries', async () => {
  const t = await open();
  await t.flush(
    URL0,
    PAGE([
      POINT(),
      POINT({
        snapshotId: 2,
        runId: 10,
        finalizedAt: '2026-02-05T00:00:00Z',
        provisional: true,
        scoreId: 22,
        evidenceState: 'VERIFIED',
        proficiency: 6.5,
        eci: 70,
        methodologyId: 4,
        changes: [
          { fromScoreId: 21, reason: 'NEW_DEMONSTRATION' },
          { fromScoreId: 20, reason: 'METHODOLOGY_CHANGE' },
        ],
        methodologyBreaks: [{ oldMethodologyId: 3, newMethodologyId: 4 }],
      }),
    ]),
  );
  t.ctl.verify();
  expect(t.text(t.el().querySelector('p')!)).toBe(
    'Before: No score (INSUFFICIENT): TOO_FEW_SOURCES. After: 6.5/10.',
  );
  expect(t.rows()).toEqual([
    [
      '#1 (run #9, 2026-01-05)',
      'No score (INSUFFICIENT): TOO_FEW_SOURCES',
      'n/a',
      'Final',
      '#3',
      'None recorded',
      'Evidence for snapshot #1',
    ],
    [
      '#2 (run #10, 2026-02-05)',
      '6.5/10',
      '70',
      'Provisional',
      '#4 Methodology boundary: #3 to #4, not directly comparable',
      'NEW_DEMONSTRATION METHODOLOGY_CHANGE',
      'Evidence for snapshot #2',
    ],
  ]);
  expect(t.el().querySelectorAll('tbody a')[1].getAttribute('href')).toBe('/ui-05?scoreId=22');
});

it('shows no comparison for one snapshot, an empty state and pages', async () => {
  const t = await open();
  await t.flush(URL0, PAGE([POINT()], 30));
  expect(t.el().querySelector('p')).toBeNull();
  const nav = t.el().querySelector('nav[aria-label="Snapshot pages"]')!;
  expect(nav.textContent).toContain('Page 1 of 2');
  nav.querySelectorAll('button')[1].click();
  await t.flush('/api/v1/developers/7/progression?competencyId=31&page=1&size=20', PAGE([], 30, 1));
  expect(t.rows()).toEqual([['No snapshots for this competency.']]);
});
