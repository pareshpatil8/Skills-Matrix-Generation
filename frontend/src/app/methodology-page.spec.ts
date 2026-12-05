import { provideHttpClient } from '@angular/common/http';
import {
  HttpTestingController,
  provideHttpClientTesting,
  TestRequest,
} from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from './app.routes';
import { SessionService } from './session';

const V = (o = {}) => ({
  id: 3,
  name: 'm-3',
  status: 'DRAFT',
  taxonomyVersionId: 2,
  mappingRuleVersion: 'map-1',
  activatedAt: null,
  ...o,
});
const DETAIL = (o = {}, decisions: unknown[] = []) => ({
  version: V(o),
  params: { decay: 0.5 },
  decisions,
  levels: [{ technology: '*', level: 0, label: 'None', interpretation: 'Opportunity shown' }],
});
const FAIL = { status: 500, statusText: 'x' };
const FAIL400 = { status: 400, statusText: 'x' };
const LIST = '/api/v1/methodologies';

async function open(permissions = ['MANAGE_METHODOLOGY'], list: unknown[] = [V()]) {
  TestBed.configureTestingModule({
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const me = TestBed.inject(SessionService).load();
  ctl.expectOne('/api/v1/auth/me').flush({ username: 'u', displayName: 'U', permissions });
  await me;
  const h = await RouterTestingHarness.create('/ui-13');
  const el = () => h.routeNativeElement!;
  const settle = async () => {
    await new Promise((r) => setTimeout(r));
    await h.fixture.whenStable();
    h.detectChanges();
  };
  const req = async (url: string, method = 'GET') => {
    let r!: TestRequest;
    await vi.waitFor(
      () => (r = ctl.expectOne((x) => x.urlWithParams === url && x.method === method)),
    );
    return r;
  };
  const flush = async (url: string, body: object | null, method = 'GET') => {
    (await req(url, method)).flush(body);
    await settle();
  };
  const q = <T extends HTMLElement>(s: string) => el().querySelector<T>(s)!;
  const text = (s: string) => q(s)?.textContent?.replace(/\s+/g, ' ').trim();
  const click = async (label: string) => {
    [...el().querySelectorAll('button')]
      .find((b) => b.textContent!.trim() === label || b.getAttribute('aria-label') === label)!
      .click();
    await settle();
  };
  const type = async (id: string, v: string) => {
    const i = q<HTMLInputElement>('#' + id);
    i.value = v;
    i.dispatchEvent(new Event('input'));
    await settle();
  };
  const submit = async (button: string) => {
    [...el().querySelectorAll('button')]
      .find((b) => b.textContent!.trim() === button)!
      .form!.dispatchEvent(new Event('submit'));
    await settle();
  };
  await flush(LIST, list);
  return { h, ctl, el, q, text, click, type, submit, flush, req, settle };
}
type T = Awaited<ReturnType<typeof open>>;

const openDetail = async (t: T, detail: object = DETAIL()) => {
  await t.click('Open m-3');
  await t.flush(`${LIST}/3`, detail);
};

it('lists versions with their state and activation, or says there are none', async () => {
  const t = await open(
    ['MANAGE_METHODOLOGY'],
    [V(), V({ id: 4, name: 'm-4', status: 'ACTIVE', activatedAt: '2026-03-04T05:06:00Z' })],
  );
  expect(t.text('h1')).toBe('Methodology studio');
  expect(t.text('p')).toBe(
    'A version becomes active only after submission and approval, by someone else, on a recorded sample review.',
  );
  const rows = [...t.el().querySelectorAll('tbody tr')].map((r) =>
    [...r.children].map((c) => c.textContent!.trim()).join(' '),
  );
  expect(rows).toEqual([
    'm-3 DRAFT #2 map-1 never Open',
    'm-4 ACTIVE #2 map-1 2026-03-04 05:06 Open',
  ]);
  expect(t.q('[role=status]')).toBeNull();
  expect(t.q('[role=alert]')).toBeNull();
  expect(t.el().querySelector('h2')).toBeNull();
  t.h.fixture.destroy();
  TestBed.resetTestingModule();
  const empty = await open(['MANAGE_METHODOLOGY'], []);
  expect(empty.text('tbody')).toBe('No methodology versions.');
});

it('shows a load error, and goes to access-denied on 403', async () => {
  TestBed.configureTestingModule({
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const me = TestBed.inject(SessionService).load();
  ctl
    .expectOne('/api/v1/auth/me')
    .flush({ username: 'u', displayName: 'U', permissions: ['APPROVE_METHODOLOGY'] });
  await me;
  const h = await RouterTestingHarness.create('/ui-13');
  expect(h.routeNativeElement!.querySelector('[role=status]')!.textContent).toBe('Loading…');
  ctl.expectOne(LIST).flush(null, FAIL);
  await vi.waitFor(() => {
    h.detectChanges();
    expect(h.routeNativeElement!.querySelector('[role=alert]')!.textContent).toBe(
      'Could not load the data. Reload the page to try again.',
    );
  });
  expect(h.routeNativeElement!.querySelector('tbody')!.textContent!.trim()).toBe(
    'No methodology versions.',
  );
});

it('opens a DRAFT for editing, saves parameters and reports server validation', async () => {
  const t = await open();
  await openDetail(
    t,
    DETAIL({}, [
      {
        decision: 'REJECTED',
        approver: 'sme',
        decidedAt: '2026-01-02T03:04:00Z',
        rationale: 'recalibrate',
        sampleReviewRef: null,
      },
    ]),
  );
  expect(t.text('h2')).toBe('m-3 (DRAFT)');
  expect(t.text('ul')).toBe('REJECTED by sme on 2026-01-02 03:04: recalibrate');
  expect(t.q<HTMLTextAreaElement>('#m-params').value).toBe('{\n  "decay": 0.5\n}');
  expect(t.el().querySelector('pre')).toBeNull();
  expect(t.el().querySelector('#m-sample')).toBeNull();

  await t.type('m-params', '{ not json');
  await t.submit('Save parameters');
  expect(t.text('[role=alert]')).toBe('The parameters are not valid JSON.');
  t.ctl.expectNone(`${LIST}/3/params`);

  await t.type('m-params', '{"decay": 2}');
  await t.submit('Save parameters');
  expect(t.q<HTMLButtonElement>('form button').disabled).toBe(true);
  const put = await t.req(`${LIST}/3/params`, 'PUT');
  expect(put.request.body).toEqual({ decay: 2 });
  put.flush({ detail: 'invalid methodology params' }, { status: 400, statusText: 'x' });
  await t.settle();
  expect(t.text('[role=alert]')).toBe('invalid methodology params');
  expect(t.q('[role=status]')).toBeNull();
  expect(t.q<HTMLButtonElement>('form button').disabled).toBe(false);

  await t.submit('Save parameters');
  await t.flush(`${LIST}/3/params`, null, 'PUT');
  await t.flush(LIST, [V()]);
  await t.flush(`${LIST}/3`, { ...DETAIL(), params: { decay: 2 } });
  expect(t.text('[role=status]')).toBe('Parameters saved.');
  expect(t.q('[role=alert]')).toBeNull();
  expect(t.q<HTMLTextAreaElement>('#m-params').value).toBe('{\n  "decay": 2\n}');
});

it('submits a DRAFT and then shows it read-only', async () => {
  const t = await open();
  await openDetail(t);
  await t.click('Submit for approval');
  const r = await t.req(`${LIST}/3/submit`, 'POST');
  expect(r.request.body).toBeNull();
  r.flush(null);
  await t.flush(LIST, [V({ status: 'PENDING' })]);
  await t.flush(`${LIST}/3`, DETAIL({ status: 'PENDING' }));
  expect(t.text('[role=status]')).toBe('Submitted for approval.');
  expect(t.text('h2')).toBe('m-3 (PENDING)');
  expect(t.el().querySelector('#m-params')).toBeNull();
  expect(t.text('pre')).toBe('{ "decay": 0.5 }');
  expect(t.el().querySelector('#m-sample')).toBeNull(); // an author without APPROVE_METHODOLOGY cannot decide
});

it('lets an approver approve on a sample reference or reject with a rationale', async () => {
  const t = await open(['APPROVE_METHODOLOGY']);
  await openDetail(t, DETAIL({ status: 'PENDING' }));
  expect(t.text('ul')).toBe('No decisions recorded.');
  expect(t.el().querySelector('#m-name')).toBeNull();
  expect(t.el().querySelector('#m-params')).toBeNull();

  await t.submit('Approve and activate');
  expect(t.q('#m-sample').getAttribute('aria-invalid')).toBe('true');
  expect(t.q('#m-rationale').getAttribute('aria-invalid')).toBe('false');
  t.ctl.expectNone(`${LIST}/3/approve`);
  await t.type('m-sample', 'pilot-review:3');
  expect(t.q('#m-sample').getAttribute('aria-invalid')).toBe('false');
  await t.submit('Approve and activate');
  const a = await t.req(`${LIST}/3/approve`, 'POST');
  expect(a.request.body).toEqual({ sampleReviewRef: 'pilot-review:3' });
  a.flush(
    { detail: 'The submitter cannot decide on their own methodology' },
    { status: 403, statusText: 'x' },
  );
  await t.settle();
  expect(t.text('[role=alert]')).toBe('The submitter cannot decide on their own methodology');

  await t.submit('Reject');
  expect(t.q('#m-rationale').getAttribute('aria-invalid')).toBe('true');
  t.ctl.expectNone(`${LIST}/3/reject`);
  await t.type('m-rationale', 'weights not calibrated');
  await t.submit('Reject');
  const r = await t.req(`${LIST}/3/reject`, 'POST');
  expect(r.request.body).toEqual({ rationale: 'weights not calibrated' });
  r.flush(null);
  await t.flush(LIST, [V()]);
  await t.flush(`${LIST}/3`, DETAIL());
  expect(t.text('[role=status]')).toBe('Rejected: the version is a draft again.');
  expect(t.text('pre')).toBe('{ "decay": 0.5 }'); // an approver cannot edit a DRAFT

  await t.click('Open m-3');
  expect([...t.el().querySelectorAll('[role=status]')].map((x) => x.textContent)).toEqual([
    'Loading…',
  ]);
  expect(t.q('[role=alert]')).toBeNull();
  await t.flush(`${LIST}/3`, DETAIL({ status: 'PENDING' }));
  await t.submit('Approve and activate');
  await t.flush(`${LIST}/3/approve`, { rescoreTasks: 2 }, 'POST');
  await t.flush(LIST, [V({ status: 'ACTIVE' })]);
  await t.flush(
    `${LIST}/3`,
    DETAIL({ status: 'ACTIVE' }, [
      {
        decision: 'APPROVED',
        approver: 'u',
        decidedAt: '2026-01-02T03:04:00Z',
        rationale: null,
        sampleReviewRef: 'pilot-review:3',
      },
    ]),
  );
  expect(t.text('[role=status]')).toBe('Approved and activated.');
  expect(t.text('ul')).toBe('APPROVED by u on 2026-01-02 03:04: pilot-review:3');
});

it('creates a new draft from a version and opens it', async () => {
  const t = await open(['MANAGE_METHODOLOGY'], [V({ status: 'ACTIVE' })]);
  await openDetail(t, DETAIL({ status: 'ACTIVE' }));
  await t.submit('Create draft');
  expect(t.q('#m-name').getAttribute('aria-invalid')).toBe('true');
  t.ctl.expectNone(LIST, 'POST');
  await t.type('m-name', 'm-5');
  await t.submit('Create draft');
  const r = await t.req(LIST, 'POST');
  expect(r.request.body).toEqual({ sourceId: 3, name: 'm-5' });
  r.flush({ id: 5 });
  await t.flush(LIST, [V({ status: 'ACTIVE' }), V({ id: 5, name: 'm-5' })]);
  await t.flush(`${LIST}/5`, DETAIL({ id: 5, name: 'm-5' }));
  expect(t.text('[role=status]')).toBe('Draft created.');
  expect(t.text('h2')).toBe('m-5 (DRAFT)');
  expect(TestBed.inject(Router).url).toBe('/ui-13');
});

it('reports a failure without details generically', async () => {
  const t = await open();
  await openDetail(t);
  await t.click('Submit for approval');
  (await t.req(`${LIST}/3/submit`, 'POST')).flush(null, FAIL);
  await t.settle();
  expect(t.text('[role=alert]')).toBe(
    'The server rejected the request. Check the values and your permissions, then try again.',
  );
});

it('shows a DRAFT level descriptor set and saves an edited set (PR-F057)', async () => {
  const t = await open();
  await openDetail(t);
  const levels = t.el().querySelectorAll('table')[1];
  expect(levels.querySelector('caption')!.textContent!.trim()).toBe('Level descriptors');
  expect([...levels.querySelectorAll('tbody tr > *')].map((c) => c.textContent!.trim())).toEqual([
    '*',
    '0',
    'None',
    'Opportunity shown',
  ]);
  expect(JSON.parse(t.q<HTMLTextAreaElement>('#m-levels').value)).toEqual(DETAIL().levels);

  await t.type('m-levels', '[ not json');
  await t.submit('Save level descriptors');
  expect(t.text('[role=alert]')).toBe('The level descriptors are not valid JSON.');
  t.ctl.expectNone(`${LIST}/3/levels`);

  const set = [{ technology: '*', level: 1, label: 'A', interpretation: 'B' }];
  await t.type('m-levels', JSON.stringify(set));
  await t.submit('Save level descriptors');
  const put = await t.req(`${LIST}/3/levels`, 'PUT');
  expect(put.request.body).toEqual({ levels: set });
  put.flush({ detail: 'Level descriptors for * must cover levels 0-10 once each' }, FAIL400);
  await t.settle();
  expect(t.text('[role=alert]')).toBe('Level descriptors for * must cover levels 0-10 once each');

  await t.submit('Save level descriptors');
  await t.flush(`${LIST}/3/levels`, null, 'PUT');
  await t.flush(LIST, [V()]);
  await t.flush(`${LIST}/3`, { ...DETAIL(), levels: set });
  expect(t.text('[role=status]')).toBe('Level descriptors saved.');
  expect(JSON.parse(t.q<HTMLTextAreaElement>('#m-levels').value)).toEqual(set);
});

it('shows level descriptors read-only, labelled experimental, or says there are none', async () => {
  const t = await open();
  await openDetail(t, {
    ...DETAIL({ status: 'ACTIVE' }),
    params: { experimental: true },
    levels: [],
  });
  const levels = t.el().querySelectorAll('table')[1];
  expect(levels.querySelector('caption')!.textContent!.trim()).toBe(
    'Level descriptors (Experimental until SME approval)',
  );
  expect(levels.querySelector('tbody')!.textContent!.trim()).toBe('No level descriptors.');
  expect(t.el().querySelector('#m-levels')).toBeNull();
});
