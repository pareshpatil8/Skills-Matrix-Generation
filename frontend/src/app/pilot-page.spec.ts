import { provideHttpClient } from '@angular/common/http';
import {
  HttpTestingController,
  provideHttpClientTesting,
  TestRequest,
} from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from './app.routes';
import { SessionService } from './session';

const bins = (...n: number[]) => [...n, ...Array(10 - n.length).fill(0)];
const DIST = (o = {}) => ({
  confident: {
    count: 2,
    proficiency: bins(0, 0, 0, 0, 1, 0, 0, 0, 0, 1),
    eci: bins(0, 0, 0, 0, 0, 1, 0, 0, 0, 1),
    noEci: 3,
  },
  lowConfidence: { count: 1, proficiency: bins(0, 0, 1), eci: bins(0, 1), noEci: 0 },
  noScore: { INSUFFICIENT: 2, UNVERIFIABLE: 1 },
  ...o,
});
const RESULT = (o = {}) => ({
  scoreId: 11,
  developer: 'Ann',
  competency: 'C',
  scopeKey: 'org',
  evidenceState: 'VERIFIED',
  proficiency: 7.5,
  eci: 80,
  lowConfidence: false,
  outcome: null,
  correctionNote: null,
  deviation: null,
  reviewer: null,
  reviewedAt: null,
  ...o,
});
const PAGE = (items: unknown[], total = items.length, page = 0) => ({
  methodologyId: 3,
  items,
  total,
  page,
  size: 20,
});
const METHODS = [
  { id: 3, name: 'm-3', status: 'ACTIVE' },
  { id: 4, name: 'm-4', status: 'PENDING' },
];
const DIST_URL = '/api/v1/pilot/distribution';
const RESULTS = (page = 0, m = '') =>
  `/api/v1/pilot/results?${m ? `methodologyId=${m}&` : ''}page=${page}&size=20`;
const REVIEWS = '/api/v1/pilot/reviews';

async function open(
  permissions = ['VIEW_ASSESSMENTS', 'MANAGE_METHODOLOGY'],
  dist: object = DIST(),
  results: object = PAGE([RESULT()]),
) {
  TestBed.configureTestingModule({
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const me = TestBed.inject(SessionService).load();
  ctl.expectOne('/api/v1/auth/me').flush({ username: 'u', displayName: 'U', permissions });
  await me;
  const h = await RouterTestingHarness.create('/ui-17');
  const el = () => h.routeNativeElement!;
  const settle = async () => {
    await new Promise((r) => setTimeout(r));
    await h.fixture.whenStable();
    h.detectChanges();
  };
  const req = async (url: string) => {
    let r!: TestRequest;
    await vi.waitFor(() => (r = ctl.expectOne((x) => x.urlWithParams === url)));
    return r;
  };
  const flush = async (url: string, body: object | null) => {
    (await req(url)).flush(body);
    await settle();
  };
  await flush('/api/v1/methodologies', METHODS);
  await flush(DIST_URL, dist);
  await flush(RESULTS(), results);
  const q = <T extends HTMLElement>(s: string) => el().querySelector<T>(s)!;
  const norm = (s: string | null) => s!.replace(/\s+/g, ' ').trim();
  const rows = (table: number) =>
    [...el().querySelectorAll('table')[table].querySelectorAll('tbody tr')].map((r) =>
      [...r.children].map((c) => norm(c.textContent)).join(' | '),
    );
  const button = async (label: string) => {
    [...el().querySelectorAll('button')]
      .find((b) => b.textContent!.trim() === label || b.getAttribute('aria-label') === label)!
      .click();
    await settle();
  };
  const choose = async (id: string, v: string) => {
    const s = q<HTMLSelectElement>('#' + id);
    s.value = v;
    s.dispatchEvent(new Event('change'));
    await settle();
  };
  const type = async (id: string, v: string) => {
    const i = q<HTMLTextAreaElement>('#' + id);
    i.value = v;
    i.dispatchEvent(new Event('input'));
    await settle();
  };
  const submit = async () => {
    q('form').dispatchEvent(new Event('submit'));
    await settle();
  };
  return { h, ctl, el, q, norm, rows, button, choose, type, submit, req, flush, settle };
}

it('shows distributions by cohort, no-score counts and the sampled results with reviews', async () => {
  const t = await open(
    ['VIEW_ASSESSMENTS'],
    DIST(),
    PAGE([
      RESULT({
        lowConfidence: true,
        outcome: 'DISAGREE',
        correctionNote: 'too high',
        deviation: 'co-author missed',
        reviewer: 'sme',
        reviewedAt: '2026-03-04T05:06:00Z',
      }),
      RESULT({
        scoreId: 12,
        developer: 'Bob',
        proficiency: null,
        evidenceState: 'INSUFFICIENT',
        eci: 10,
        outcome: 'AGREE',
        reviewer: 'sme',
        reviewedAt: '2026-03-05T00:00:00Z',
      }),
    ]),
  );
  expect(
    [...t.q('#p-method').querySelectorAll('option')].map((o) => o.textContent!.trim()),
  ).toEqual(['Active version', 'm-3 (ACTIVE)', 'm-4 (PENDING)']);
  expect([...t.q('thead').querySelectorAll('th')].map((c) => c.textContent!.trim())).toEqual([
    'Bin',
    'Proficiency, confident (2)',
    'Proficiency, low confidence (1)',
    'ECI bin',
    'ECI, confident',
    'ECI, low confidence',
  ]);
  const dist = t.rows(0);
  expect(dist).toHaveLength(10);
  expect(dist[0]).toBe('0–1 | 0 | 0 | 0–10 | 0 | 0');
  expect(dist[1]).toBe('1–2 | 0 | 0 | 10–20 | 0 | 1');
  expect(dist[2]).toBe('2–3 | 0 | 1 | 20–30 | 0 | 0');
  expect(dist[4]).toBe('4–5 | 1 | 0 | 40–50 | 0 | 0');
  expect(dist[9]).toBe('9–10 | 1 | 0 | 90–100 | 1 | 0');
  expect(t.norm(t.el().textContent)).toContain(
    'Scored without an ECI (not in the ECI bins): confident 3, low confidence 0.',
  );
  expect([...t.q('ul').children].map((li) => t.norm(li.textContent))).toEqual([
    'INSUFFICIENT: 2',
    'UNVERIFIABLE: 1',
  ]);
  expect(t.rows(1)).toEqual([
    'Ann | C | org | 7.5/10 | 80 | Low (ECI capped) | DISAGREE by sme on 2026-03-04. Correction: too high. Deviation: co-author missed.',
    'Bob | C | org | No score (INSUFFICIENT): no reason recorded | 10 | Not capped | AGREE by sme on 2026-03-05. Correction: none. Deviation: none.',
  ]);
  expect(t.el().querySelector('[role=status]')).toBeNull();
  expect(t.el().querySelector('[role=alert]')).toBeNull();
  expect(t.el().querySelector('button')).toBeNull(); // a viewer cannot review, and one page needs no pager
});

it('reports empty cohorts and results', async () => {
  const t = await open(['VIEW_ASSESSMENTS'], DIST({ noScore: {} }), PAGE([]));
  expect(t.norm(t.q('ul').textContent)).toBe('None.');
  expect(t.rows(1)).toEqual(['No results for this methodology.']);
  expect(t.el().querySelectorAll('table')[1].querySelector('td')!.getAttribute('colspan')).toBe(
    '7',
  );
  t.h.fixture.destroy();
  TestBed.resetTestingModule();
  const reviewer = await open(['VIEW_ASSESSMENTS', 'APPROVE_METHODOLOGY'], DIST(), PAGE([]));
  expect(
    reviewer.el().querySelectorAll('table')[1].querySelector('td')!.getAttribute('colspan'),
  ).toBe('8');
});

it('switches methodology and pages through results', async () => {
  const t = await open(undefined, DIST(), PAGE([RESULT()], 45));
  await t.button('Review Ann C');
  expect(t.q('form')).not.toBeNull();
  await t.choose('p-method', '4');
  expect(t.el().querySelector('form')).toBeNull();
  await t.flush(`${DIST_URL}?methodologyId=4`, DIST());
  await t.flush(RESULTS(0, '4'), PAGE([RESULT()], 45));
  await t.button('Next');
  await t.flush(RESULTS(1, '4'), PAGE([RESULT({ scoreId: 13, developer: 'Cy' })], 45, 1));
  expect(t.rows(1)[0]).toContain('Cy');
  await t.choose('p-method', '');
  await t.flush(DIST_URL, DIST());
  await t.flush(RESULTS(), PAGE([RESULT()]));
  t.ctl.verify();
});

it('records a review: a disagreement needs a note, the outcome resets, results reload', async () => {
  const t = await open(undefined, DIST(), PAGE([RESULT()], 45, 0));
  await t.button('Review Ann C');
  expect(t.norm(t.q('h2#p-form-title').textContent)).toBe('Review Ann, C');
  expect(t.el().querySelector('[role=alert]')).toBeNull();
  expect(t.q<HTMLButtonElement>('form button[type=submit]').disabled).toBe(false);
  await t.choose('p-outcome', 'DISAGREE');
  expect(t.q('#p-note').getAttribute('aria-invalid')).toBe('false');
  await t.submit();
  expect(t.q('#p-note').getAttribute('aria-invalid')).toBe('true');
  t.ctl.expectNone(REVIEWS);
  await t.type('p-note', 'too high');
  expect(t.q('#p-note').getAttribute('aria-invalid')).toBe('false');
  await t.type('p-deviation', 'co-author missed');
  await t.submit();
  expect(t.q<HTMLButtonElement>('form button[type=submit]').disabled).toBe(true);
  const r = await t.req(REVIEWS);
  expect(r.request.method).toBe('POST');
  expect(r.request.body).toEqual({
    scoreId: 11,
    outcome: 'DISAGREE',
    correctionNote: 'too high',
    deviation: 'co-author missed',
  });
  r.flush({ detail: 'Unknown competency result' }, { status: 404, statusText: 'x' });
  await t.settle();
  expect(t.norm(t.q('[role=alert]').textContent)).toBe('Unknown competency result');
  expect(t.q<HTMLButtonElement>('form button[type=submit]').disabled).toBe(false);
  await t.submit();
  expect(t.el().querySelector('[role=alert]')).toBeNull();
  (await t.req(REVIEWS)).flush(null, { status: 500, statusText: 'x' });
  await t.settle();
  expect(t.norm(t.q('[role=alert]').textContent)).toBe(
    'The server rejected the request. Check the values and your permissions, then try again.',
  );

  await t.button('Review Ann C');
  expect(t.el().querySelector('[role=alert]')).toBeNull();
  expect(t.q<HTMLSelectElement>('#p-outcome').value).toBe('AGREE');
  await t.submit();
  const ok = await t.req(REVIEWS);
  expect(ok.request.body).toEqual({
    scoreId: 11,
    outcome: 'AGREE',
    correctionNote: '',
    deviation: '',
  });
  ok.flush(null);
  await t.flush(
    RESULTS(0),
    PAGE([RESULT({ outcome: 'AGREE', reviewer: 'u', reviewedAt: '2026-03-06T00:00:00Z' })], 45, 0),
  );
  expect(t.el().querySelector('form')).toBeNull();
  expect(t.norm(t.q('[role=status]').textContent)).toBe('Review recorded.');
  expect(t.rows(1)[0]).toContain('AGREE by u on 2026-03-06');

  await t.button('Review Ann C');
  expect(t.el().querySelector('[role=status]')).toBeNull();
  await t.button('Cancel');
  expect(t.el().querySelector('form')).toBeNull();
});

it('shows a load error', async () => {
  TestBed.configureTestingModule({
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const me = TestBed.inject(SessionService).load();
  ctl
    .expectOne('/api/v1/auth/me')
    .flush({ username: 'u', displayName: 'U', permissions: ['VIEW_ASSESSMENTS'] });
  await me;
  const h = await RouterTestingHarness.create('/ui-17');
  expect(h.routeNativeElement!.querySelector('[role=status]')!.textContent).toBe('Loading…');
  ctl.expectOne('/api/v1/methodologies').flush(null, { status: 500, statusText: 'x' });
  await vi.waitFor(() => {
    h.detectChanges();
    expect(h.routeNativeElement!.querySelector('[role=alert]')!.textContent).toBe(
      'Could not load the data. Reload the page to try again.',
    );
  });
  expect(h.routeNativeElement!.querySelectorAll('option')).toHaveLength(1);
  ctl.verify();
});
