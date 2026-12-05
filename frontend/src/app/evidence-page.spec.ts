import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from './app.routes';
import { SessionService } from './session';

const EXP = (o = {}) => ({
  competency: 'JAVA_CORE',
  scopeKey: 'sk1',
  asOf: '2026-03-04T10:20:00Z',
  evidenceState: 'VERIFIED',
  proficiency: 6,
  insufficientReason: null,
  eci: 55,
  eciBreakdown: [
    { dimension: 'RECENCY', observedValue: 0.4, weight: 0.2, capReason: 'STALE_EVIDENCE' },
    { dimension: 'EVIDENCE_COVERAGE', observedValue: 0.9, weight: 0.3, capReason: null },
  ],
  methodology: { name: 'M1', status: 'ACTIVE', experimental: false },
  level: { technology: '*', level: 6, label: 'Proficient', interpretation: 'Production quality' },
  ...o,
});
const ITEM = {
  observationId: 101,
  claimType: 'IMPLEMENTED',
  validation: { outcome: 'CONFIRMED', validatorVersion: 'v2' },
  attribution: { developerId: 7, role: 'AUTHOR', confidence: 0.9 },
  references: [
    {
      system: 'GITLAB',
      projectRef: 'g/a',
      objectExternalId: 'mr-5',
      revision: 3,
      path: 'src/A.java',
      lineFrom: 10,
      lineTo: 20,
      sourceAvailable: true,
    },
    {
      system: 'SONARQUBE',
      projectRef: 'g/b',
      objectExternalId: 'i-9',
      revision: 1,
      path: 'B.java',
      lineFrom: 1,
      lineTo: 2,
      sourceAvailable: false,
    },
  ],
  contributions: [
    { indicator: 'TESTS', amount: 2 },
    { indicator: 'DESIGN', amount: 1 },
  ],
};
const PAGE = (items: unknown[], total = items.length, page = 0) => ({
  items,
  total,
  page,
  size: 20,
});

async function open(url = '/ui-05?scoreId=21', permissions = ['VIEW_ASSESSMENTS']) {
  TestBed.configureTestingModule({
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const me = TestBed.inject(SessionService).load();
  ctl.expectOne('/api/v1/auth/me').flush({ username: 'u', displayName: 'U', permissions });
  await me;
  const h = await RouterTestingHarness.create(url);
  const el = () => h.routeNativeElement!;
  const flush = async (u: string, body: object | null) => {
    await vi.waitFor(() => ctl.expectOne((r) => r.urlWithParams === u).flush(body));
    await h.fixture.whenStable();
    h.detectChanges();
  };
  const text = (e: Element) => e.textContent!.replace(/\s+/g, ' ').trim();
  const table = (n: number) =>
    [...el().querySelectorAll('table')[n].querySelectorAll('tbody tr')].map((r) =>
      [...r.children].map(text),
    );
  return { h, ctl, el, flush, text, table };
}

it('asks for a result when none is chosen and loads nothing', async () => {
  const t = await open('/ui-05');
  t.ctl.verify();
  expect(t.el().querySelector('h1')!.textContent).toBe('Evidence explorer');
  expect(t.el().querySelector('[role=status], [role=alert]')).toBeNull();
  expect(t.text(t.el().querySelector('p')!)).toBe(
    "Open evidence from a developer's skill profile.",
  );
  expect(t.el().querySelector('p a')!.getAttribute('href')).toBe('/ui-03');
});

it('shows the explanation, observations with provenance and the human ratings', async () => {
  const t = await open();
  await t.flush('/api/v1/competency-results/21/explanation', EXP());
  await t.flush('/api/v1/competency-results/21/ratings', [
    { id: 1, rater: 'mgr', kind: 'MANAGER', rating: 7, state: 'APPROVED', rationale: 'solid' },
  ]);
  await t.flush('/api/v1/competency-results/21/disputes', [
    {
      id: 3,
      openedBy: 'mgr',
      reason: 'wrong repo',
      evidenceRefs: 'MR 12',
      status: 'ACCEPTED',
      resolvedBy: 'boss',
      resolution: 're-run',
    },
    {
      id: 4,
      openedBy: 'mgr',
      reason: 'identity',
      evidenceRefs: null,
      status: 'OPEN',
      resolvedBy: null,
      resolution: null,
    },
  ]);
  await t.flush('/api/v1/competency-results/21/evidence?page=0&size=20', PAGE([ITEM]));
  t.ctl.verify();
  expect(t.el().querySelector('h2')!.textContent).toBe('JAVA_CORE');
  expect(
    [...t.el().querySelectorAll('dt')].map(
      (d) => `${d.textContent}=${t.text(d.nextElementSibling!)}`,
    ),
  ).toEqual([
    'Proficiency=6/10',
    'ECI=55',
    'Scope=sk1',
    'Assessed (UTC)=2026-03-04 10:20',
    'Methodology=M1 (ACTIVE)',
    'Level descriptor=Level 6 Proficient: Production quality',
  ]);
  expect(t.table(0)).toEqual([
    ['RECENCY', '0.4', '0.2', 'STALE_EVIDENCE'],
    ['EVIDENCE_COVERAGE', '0.9', '0.3', 'none'],
  ]);
  expect(t.text(t.el().querySelectorAll('caption')[1])).toBe('Observations (1)');
  expect(t.table(1)).toEqual([
    [
      '#101 IMPLEMENTED',
      'CONFIRMED (validator v2)',
      'Developer #7, AUTHOR, confidence 0.9',
      'GITLAB g/a mr-5 rev 3: src/A.java lines 10-20 SONARQUBE g/b i-9 rev 1: B.java lines 1-2 (source no longer available)',
      'TESTS 2 DESIGN 1',
    ],
  ]);
  expect(t.table(2)).toEqual([['mgr', 'MANAGER', '7', 'APPROVED', 'solid']]);
  expect(t.el().textContent).not.toContain('No human ratings');
  expect(t.table(3)).toEqual([
    ['mgr', 'wrong repo', 'MR 12', 'ACCEPTED', 'boss: re-run'],
    ['mgr', 'identity', 'none', 'OPEN', 'open'],
  ]);
  expect(t.el().textContent).not.toContain('No disputes');
});

it('works without ratings, observations or breakdown and labels an insufficient result (AT-09, AT-14)', async () => {
  const t = await open();
  await t.flush(
    '/api/v1/competency-results/21/explanation',
    EXP({
      evidenceState: 'INSUFFICIENT',
      proficiency: null,
      eci: null,
      insufficientReason: 'NO_EVIDENCE',
      eciBreakdown: [],
      methodology: { name: 'M2', status: 'DRAFT', experimental: true },
      level: null,
    }),
  );
  await t.flush('/api/v1/competency-results/21/ratings', []);
  await t.flush('/api/v1/competency-results/21/disputes', []);
  await t.flush('/api/v1/competency-results/21/evidence?page=0&size=20', PAGE([], 45));
  expect(t.el().textContent).toContain('No disputes recorded.');
  expect(t.text(t.el().querySelector('aside[role=note]')!)).toBe(
    'Evidence-based engineering advisory; does not measure all dimensions of professional performance. ' +
      'No score means incomplete coverage, not low proficiency. Not for sole use in adverse employment decisions.',
  );
  expect(t.text(t.el().querySelector('dd')!)).toBe('No score (INSUFFICIENT): NO_EVIDENCE');
  expect(t.text(t.el().querySelectorAll('dd')[1])).toBe('n/a');
  expect(t.text(t.el().querySelectorAll('dd')[4])).toBe('M2 (DRAFT, Experimental)');
  expect(t.text(t.el().querySelectorAll('dd')[5])).toBe('n/a');
  expect(t.table(0)).toEqual([['No ECI breakdown.']]);
  expect(t.table(1)).toEqual([['No observations.']]);
  expect(t.el().querySelectorAll('table')).toHaveLength(2);
  expect(t.el().textContent).toContain(
    'No human ratings recorded. The automated advisory result stands without them.',
  );
  const nav = t.el().querySelector('nav[aria-label="Observation pages"]')!;
  expect(nav.textContent).toContain('Page 1 of 3');
  nav.querySelectorAll('button')[1].click();
  await t.flush('/api/v1/competency-results/21/evidence?page=1&size=20', PAGE([ITEM], 45, 1));
  expect(t.table(1)[0][0]).toBe('#101 IMPLEMENTED');
});

it('labels a technology-specific level descriptor of an experimental methodology', async () => {
  const t = await open();
  await t.flush(
    '/api/v1/competency-results/21/explanation',
    EXP({
      methodology: { name: 'M2', status: 'DRAFT', experimental: true },
      level: {
        technology: 'KAFKA',
        level: 7,
        label: 'Highly proficient',
        interpretation: 'Ordering',
      },
    }),
  );
  await t.flush('/api/v1/competency-results/21/ratings', []);
  await t.flush('/api/v1/competency-results/21/disputes', []);
  expect(t.text(t.el().querySelectorAll('dd')[5])).toBe(
    'Level 7 Highly proficient (KAFKA): Ordering (Experimental)',
  );
});

const OPEN = {
  id: 4,
  openedBy: 'mgr',
  reason: 'identity',
  evidenceRefs: null,
  status: 'OPEN',
  resolvedBy: null,
  resolution: null,
};
const DONE = { ...OPEN, id: 3, status: 'ACCEPTED', resolvedBy: 'boss', resolution: 'ok' };
const D = '/api/v1/competency-results/21/disputes';

async function loaded(permissions: string[], disputes: object[]) {
  const t = await open('/ui-05?scoreId=21', permissions);
  await t.flush('/api/v1/competency-results/21/explanation', EXP());
  await t.flush('/api/v1/competency-results/21/ratings', []);
  await t.flush(D, disputes);
  await t.flush('/api/v1/competency-results/21/evidence?page=0&size=20', PAGE([]));
  const type = (sel: string, v: string) => {
    const e = t.el().querySelector<HTMLInputElement>(sel)!;
    e.value = v;
    e.dispatchEvent(new Event('input'));
    e.dispatchEvent(new Event('change'));
  };
  const submit = async (form: string) => {
    t.el().querySelector<HTMLFormElement>(form)!.dispatchEvent(new Event('submit'));
    await t.h.fixture.whenStable();
    t.h.detectChanges();
  };
  const post = async (u: string, body: object, status = 200, reply: object = {}) => {
    const r = await vi.waitFor(() => t.ctl.expectOne(u));
    expect(r.request.method).toBe('POST');
    expect(r.request.body).toEqual(body);
    r.flush(reply, { status, statusText: 'x' });
    await vi.waitFor(() => {
      t.h.detectChanges();
      expect(status < 300 || t.el().querySelector('[role=alert]')).toBeTruthy();
    });
  };
  return { ...t, type, submit, post };
}

it('offers no dispute actions without the permissions', async () => {
  const t = await loaded(['VIEW_ASSESSMENTS'], [OPEN]);
  expect(t.el().querySelector('form')).toBeNull();
  expect(t.el().querySelector('table button')).toBeNull();
});

it('files a dispute: requires a reason, sends it, reloads the list and clears the form', async () => {
  const t = await loaded(['VIEW_ASSESSMENTS', 'RATE_RESULTS'], []);
  expect(t.text(t.el().querySelector('#e-raise-title')!)).toBe('Raise dispute');
  expect(t.el().querySelector('label[for=e-reason]')!.textContent).toBe('Reason (required)');
  expect(t.el().querySelector('label[for=e-refs]')!.textContent).toBe(
    'Evidence references (optional)',
  );
  expect(t.el().querySelector('[role=alert]')).toBeNull();
  expect(t.el().querySelector('#e-reason')!.getAttribute('aria-invalid')).toBe('false');
  await t.submit('form');
  t.ctl.verify();
  expect(t.text(t.el().querySelector('[role=alert]')!)).toBe('A reason is required.');
  expect(t.el().querySelector('#e-reason')!.getAttribute('aria-invalid')).toBe('true');
  t.type('#e-reason', 'wrong repo');
  t.type('#e-refs', 'MR 12');
  await t.submit('form');
  await t.post(D, { reason: 'wrong repo', evidenceRefs: 'MR 12' }, 201);
  await t.flush(D, [{ ...OPEN, reason: 'wrong repo', evidenceRefs: 'MR 12' }]);
  expect(t.table(2)[0].slice(1, 4)).toEqual(['wrong repo', 'MR 12', 'OPEN']);
  expect(t.el().querySelector<HTMLTextAreaElement>('#e-reason')!.value).toBe('');
  expect(t.el().querySelector('[role=alert]')).toBeNull();
  t.type('#e-reason', 'again');
  await t.submit('form');
  await t.post(D, { reason: 'again', evidenceRefs: null }, 201);
  await t.flush(D, [OPEN]);
});

it('shows the API reason when filing fails and keeps the input', async () => {
  const t = await loaded(['VIEW_ASSESSMENTS', 'RATE_RESULTS'], []);
  t.type('#e-reason', 'x');
  await t.submit('form');
  await t.post(D, { reason: 'x', evidenceRefs: null }, 400, { detail: 'reason too long' });
  expect(t.text(t.el().querySelector('[role=alert]')!)).toBe('reason too long');
  expect(t.el().querySelector<HTMLTextAreaElement>('#e-reason')!.value).toBe('x');
  await t.submit('form');
  await t.post(D, { reason: 'x', evidenceRefs: null }, 500);
  expect(t.text(t.el().querySelector('[role=alert]')!)).toBe(
    'Could not save the dispute. Try again.',
  );
});

it('resolves an open dispute with an outcome and a note, then reloads', async () => {
  const t = await loaded(['VIEW_ASSESSMENTS', 'APPROVE_OFFICIAL_RATING'], [DONE, OPEN]);
  expect(t.el().querySelector('form')).toBeNull();
  const buttons = t.el().querySelectorAll('table button');
  expect(buttons).toHaveLength(1);
  expect(buttons[0].getAttribute('aria-label')).toBe('Resolve dispute #4');
  expect(t.text(buttons[0])).toBe('Resolve');
  (buttons[0] as HTMLButtonElement).click();
  t.h.detectChanges();
  expect(t.text(t.el().querySelector('#e-res-title')!)).toBe('Resolve dispute #4');
  expect(t.el().querySelector('label[for=e-rationale]')!.textContent).toBe(
    'Resolution note (required)',
  );
  expect(t.el().querySelector('#e-rationale')!.getAttribute('aria-invalid')).toBe('false');
  expect(t.el().querySelector<HTMLSelectElement>('#e-outcome')!.value).toBe('ACCEPTED');
  await t.submit('form');
  t.ctl.verify();
  expect(t.text(t.el().querySelector('[role=alert]')!)).toBe('A resolution note is required.');
  expect(t.el().querySelector('#e-rationale')!.getAttribute('aria-invalid')).toBe('true');
  t.type('#e-outcome', 'REJECTED');
  t.type('#e-rationale', 'no basis');
  await t.submit('form');
  await t.post('/api/v1/disputes/4/resolve', { outcome: 'REJECTED', rationale: 'no basis' });
  await t.flush(D, [
    DONE,
    { ...OPEN, status: 'REJECTED', resolvedBy: 'boss', resolution: 'no basis' },
  ]);
  expect(t.el().querySelector('form')).toBeNull();
  expect(t.el().querySelector('table button')).toBeNull();
  expect(t.table(2)[1][4]).toBe('boss: no basis');
});

it('shows the 403 and 409 reasons on resolve, keeps the form, and can cancel', async () => {
  const t = await loaded(['VIEW_ASSESSMENTS', 'APPROVE_OFFICIAL_RATING'], [OPEN]);
  t.el().querySelector<HTMLButtonElement>('table button')!.click();
  t.h.detectChanges();
  t.type('#e-rationale', 'n');
  await t.submit('form');
  await t.post('/api/v1/disputes/4/resolve', { outcome: 'ACCEPTED', rationale: 'n' }, 403, {
    detail: 'The opener cannot resolve their own dispute',
  });
  expect(t.text(t.el().querySelector('[role=alert]')!)).toBe(
    'The opener cannot resolve their own dispute',
  );
  expect(t.el().querySelector('form')).not.toBeNull();
  await t.submit('form');
  await t.post('/api/v1/disputes/4/resolve', { outcome: 'ACCEPTED', rationale: 'n' }, 409, {
    detail: 'Only an open dispute can be resolved',
  });
  expect(t.text(t.el().querySelector('[role=alert]')!)).toBe(
    'Only an open dispute can be resolved',
  );
  [...t.el().querySelectorAll('button')].find((b) => b.textContent === 'Cancel')!.click();
  t.h.detectChanges();
  expect(t.el().querySelector('form')).toBeNull();
  t.el().querySelector<HTMLButtonElement>('table button')!.click();
  t.h.detectChanges();
  expect(t.el().querySelector<HTMLTextAreaElement>('#e-rationale')!.value).toBe('');
  expect(t.el().querySelector<HTMLSelectElement>('#e-outcome')!.value).toBe('ACCEPTED');
});
