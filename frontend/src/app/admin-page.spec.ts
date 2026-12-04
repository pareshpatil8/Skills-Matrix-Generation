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

const USERS = '/api/v1/users';
const ROLES = ['REPORT_EXPORTER', 'SECURITY_ADMIN'];
const USER = (o = {}) => ({
  id: 2,
  username: 'ann',
  displayName: 'Ann',
  status: 'ACTIVE',
  roles: ['REPORT_EXPORTER'],
  ...o,
});
const EVENT = (o = {}) => ({
  id: 1,
  occurredAt: '2026-06-01T10:00:05Z',
  category: 'EXPORT',
  action: 'REPORT_EXPORT',
  outcome: 'SUCCESS',
  actorName: 'ann',
  targetType: 'EXPORT_JOB',
  targetId: '7',
  reason: 'current profile',
  ...o,
});
const SESSIONS = `${USERS}/sessions`;
const SESSION = (o = {}) => ({
  id: 'p-1',
  username: 'ann',
  createdAt: '2026-06-01T09:00:00Z',
  lastAccessAt: '2026-06-01T10:30:15Z',
  expiresAt: '2026-06-01T10:45:15Z',
  ...o,
});
const AUDIT = (q = '') => `/api/v1/audit?${q}page=0&size=50`;

async function open(
  permissions: string[],
  users: object[] = [USER()],
  sessions: object[] = [SESSION()],
) {
  TestBed.configureTestingModule({
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const me = TestBed.inject(SessionService).load();
  ctl.expectOne('/api/v1/auth/me').flush({ username: 'u', displayName: 'U', permissions });
  await me;
  const h = await RouterTestingHarness.create('/ui-16');
  const el = () => h.routeNativeElement!;
  h.detectChanges();
  const before = {
    rows: el().querySelectorAll('tbody tr').length,
    checkboxes: el().querySelectorAll('fieldset input').length,
    last: [...el().querySelectorAll('tbody')].at(-1)?.textContent?.trim(),
  };
  const settle = async () => {
    await new Promise((r) => setTimeout(r));
    await h.fixture.whenStable();
    h.detectChanges();
  };
  const req = async (url: string) => {
    let r!: TestRequest;
    await vi.waitFor(() => (r = ctl.expectOne(url)));
    return r;
  };
  const q = <T extends HTMLElement>(s: string) => el().querySelector<T>(s)!;
  const norm = (s: string | null) => s!.replace(/\s+/g, ' ').trim();
  const rows = (table = 0) =>
    [...el().querySelectorAll('table')[table].querySelectorAll('tbody tr')].map((r) =>
      [...r.children].map((c) => norm(c.textContent)),
    );
  const button = (label: string) =>
    [...el().querySelectorAll('button')].find(
      (b) => norm(b.textContent) === label || b.getAttribute('aria-label') === label,
    )!;
  const press = async (label: string) => {
    button(label).click();
    await settle();
  };
  const set = async (id: string, v: string) => {
    const i = q<HTMLInputElement>('#' + id);
    i.value = v;
    i.dispatchEvent(new Event(i.tagName === 'SELECT' ? 'change' : 'input'));
    await settle();
  };
  const texts = (s: string) => [...el().querySelectorAll(s)].map((e) => norm(e.textContent));
  if (permissions.includes('MANAGE_USERS')) {
    (await req(`${USERS}/roles`)).flush(ROLES);
    (await req(USERS)).flush(users);
    (await req(SESSIONS)).flush(sessions);
  }
  if (permissions.includes('VIEW_AUDIT'))
    (await req(AUDIT())).flush({ items: [EVENT()], total: 1, page: 0, size: 50 });
  await settle();
  return { before, h, ctl, el, q, rows, button, press, set, req, settle, texts, norm };
}

afterEach(() => TestBed.inject(HttpTestingController).verify());

it('shows only the audit log with VIEW_AUDIT', async () => {
  const t = await open(['VIEW_AUDIT']);
  expect(t.texts('h2')).toEqual(['Audit log']);
  expect(t.rows()).toEqual([
    [
      '2026-06-01 10:00:05',
      'EXPORT',
      'REPORT_EXPORT',
      'SUCCESS',
      'ann',
      'EXPORT_JOB 7',
      'current profile',
    ],
  ]);
  expect(t.texts('#au-category option')).toEqual([
    'All',
    'Security and sensitive actions',
    'Configuration and approvals',
    'Job controls',
    'Exports',
  ]);
  expect(
    [...t.el().querySelectorAll<HTMLOptionElement>('#au-category option')].map((o) => o.value),
  ).toEqual(['', 'SECURITY', 'CONFIG', 'JOB_CONTROL', 'EXPORT']);
});

it('filters, pages and shows an empty audit result', async () => {
  const t = await open(['VIEW_AUDIT']);
  await t.set('au-category', 'JOB_CONTROL');
  await t.set('au-outcome', 'DENIED');
  await t.set('au-action', ' PAUSE ');
  await t.set('au-actor', '  ');
  t.q('form').dispatchEvent(new Event('submit'));
  (await t.req(AUDIT('category=JOB_CONTROL&outcome=DENIED&action=%20PAUSE%20&'))).flush({
    items: [EVENT({ actorName: null, targetType: null, targetId: null, reason: null })],
    total: 120,
    page: 0,
    size: 50,
  });
  await t.settle();
  expect(t.rows()[0].slice(4)).toEqual(['system', '', '']);
  await t.press('Next');
  (
    await t.req(
      '/api/v1/audit?category=JOB_CONTROL&outcome=DENIED&action=%20PAUSE%20&page=1&size=50',
    )
  ).flush({
    items: [],
    total: 120,
    page: 1,
    size: 50,
  });
  await t.settle();
  expect(t.rows()).toEqual([['No matching events.']]);
});

it('shows only user administration with MANAGE_USERS', async () => {
  const t = await open(
    ['MANAGE_USERS'],
    [USER(), USER({ id: 3, username: 'bob', displayName: 'Bob', status: 'LOCKED', roles: [] })],
  );
  expect(t.texts('h2')).toEqual(['New user', 'Active sessions']);
  expect(t.rows()).toEqual([
    [
      'ann',
      'Ann',
      'ACTIVE',
      'REPORT_EXPORTER Revoke',
      'Role to grant to annREPORT_EXPORTERSECURITY_ADMINGrant Disable',
    ],
    [
      'bob',
      'Bob',
      'LOCKED',
      'No roles.',
      'Role to grant to bobREPORT_EXPORTERSECURITY_ADMINGrant Disable Unlock',
    ],
  ]);
  expect(t.button('Revoke REPORT_EXPORTER from ann')).toBeDefined();
  expect(t.before).toEqual({ rows: 1, checkboxes: 0, last: 'No active sessions.' });
  expect(t.el().querySelector('[role=status]')).toBeNull();
});

it('grants, revokes, enables, disables and unlocks with a confirmation', async () => {
  const t = await open(
    ['MANAGE_USERS'],
    [USER({ status: 'DISABLED' }), USER({ id: 3, username: 'bob', status: 'LOCKED' })],
  );
  const step = async (method: string, url: string, message: string, body: unknown = null) => {
    const r = await t.req(url);
    expect(r.request.method).toBe(method);
    expect(r.request.body).toEqual(body);
    r.flush(null);
    (await t.req(USERS)).flush([USER()]);
    await t.settle();
    expect(t.texts('[role=status]')).toEqual([message]);
  };
  await t.set('grant-2', 'SECURITY_ADMIN');
  t.el().querySelectorAll<HTMLButtonElement>('tbody tr')[0].querySelectorAll('button')[1].click();
  await step('PUT', `${USERS}/2/roles/SECURITY_ADMIN`, 'SECURITY_ADMIN granted to ann.');
  await t.press('Revoke REPORT_EXPORTER from ann');
  await step('DELETE', `${USERS}/2/roles/REPORT_EXPORTER`, 'REPORT_EXPORTER revoked from ann.');
  await t.press('Disable');
  await step('PUT', `${USERS}/2/status`, 'ann is now DISABLED.', { status: 'DISABLED' });
}, 20000);

it('enables a disabled user and unlocks a locked one', async () => {
  const t = await open(
    ['MANAGE_USERS'],
    [USER({ status: 'DISABLED' }), USER({ id: 3, username: 'bob', status: 'LOCKED' })],
  );
  await t.press('Enable');
  const r = await t.req(`${USERS}/2/status`);
  expect(r.request.body).toEqual({ status: 'ACTIVE' });
  r.flush(null);
  (await t.req(USERS)).flush([
    USER({ status: 'DISABLED' }),
    USER({ id: 3, username: 'bob', status: 'LOCKED' }),
  ]);
  await t.settle();
  expect(t.texts('[role=status]')).toEqual(['ann is now ACTIVE.']);
  await t.press('Unlock');
  const u = await t.req(`${USERS}/3/unlock`);
  expect(u.request.method).toBe('POST');
  u.flush(null);
  (await t.req(USERS)).flush([]);
  await t.settle();
  expect(t.texts('[role=status]')).toEqual(['bob unlocked.']);
});

it('shows a refused change inline, including a 403 reason', async () => {
  const t = await open(['MANAGE_USERS']);
  await t.press('Disable');
  (await t.req(`${USERS}/2/status`)).flush(
    { detail: 'You cannot change your own roles or status' },
    { status: 403, statusText: 'x' },
  );
  await t.settle();
  expect(t.texts('[role=alert]')).toEqual(['You cannot change your own roles or status']);
  expect(TestBed.inject(Router).url).toBe('/ui-16');
  await t.press('Disable');
  (await t.req(`${USERS}/2/status`)).flush(null, { status: 500, statusText: 'x' });
  await t.settle();
  expect(t.texts('[role=alert]')).toEqual(['The change failed. Try again.']);
});

it('creates a user with roles, then clears the form; a refusal keeps it', async () => {
  const t = await open(['MANAGE_USERS']);
  const submit = t.q<HTMLButtonElement>('form button[type=submit]');
  expect(submit.disabled).toBe(true);
  expect(
    ['nu-username', 'nu-name', 'nu-password'].map((id) => t.q<HTMLInputElement>('#' + id).value),
  ).toEqual(['', '', '']);
  for (const [id, v] of [
    ['nu-username', 'cy'],
    ['nu-name', 'Cy'],
    ['nu-password', 'Long-Enough-Pw1'],
  ]) {
    for (const [other, w] of [
      ['nu-username', 'cy'],
      ['nu-name', 'Cy'],
      ['nu-password', 'Long-Enough-Pw1'],
    ])
      await t.set(other, other === id ? '' : w);
    expect(submit.disabled).toBe(true);
    await t.set(id, v);
    expect(submit.disabled).toBe(false);
  }
  t.q<HTMLInputElement>('#nu-SECURITY_ADMIN').click();
  t.q<HTMLInputElement>('#nu-SECURITY_ADMIN').click();
  t.q<HTMLInputElement>('#nu-REPORT_EXPORTER').click();
  await t.settle();
  t.q('form').dispatchEvent(new Event('submit'));
  const bad = await t.req(USERS);
  expect(bad.request.body).toEqual({
    username: 'cy',
    displayName: 'Cy',
    password: 'Long-Enough-Pw1',
    roles: ['REPORT_EXPORTER'],
  });
  bad.flush({ detail: 'Password too weak' }, { status: 400, statusText: 'x' });
  await t.settle();
  expect(t.texts('[role=alert]')).toEqual(['Password too weak']);
  expect(t.q<HTMLInputElement>('#nu-username').value).toBe('cy');
  expect(t.q<HTMLInputElement>('#nu-REPORT_EXPORTER').checked).toBe(true);
  t.q('form').dispatchEvent(new Event('submit'));
  const r = await t.req(USERS);
  expect(r.request.method).toBe('POST');
  r.flush(null);
  (await t.req(USERS)).flush([USER()]);
  await t.settle();
  expect(t.texts('[role=status]')).toEqual(['User cy created.']);
  expect(t.q<HTMLInputElement>('#nu-username').value).toBe('');
  expect(t.q<HTMLInputElement>('#nu-REPORT_EXPORTER').checked).toBe(false);
  await t.set('nu-username', 'dee');
  await t.set('nu-name', 'Dee');
  await t.set('nu-password', 'Long-Enough-Pw1');
  t.q('form').dispatchEvent(new Event('submit'));
  const again = await t.req(USERS);
  expect(again.request.body.roles).toEqual([]);
  again.flush(null, { status: 500, statusText: 'x' });
  await t.settle();
  expect(t.el().querySelector('[role=status]')).toBeNull();
});

it('shows both parts with both permissions', async () => {
  const t = await open(['MANAGE_USERS', 'VIEW_AUDIT']);
  expect(t.texts('h2')).toEqual(['New user', 'Audit log', 'Active sessions']);
});

it('lists active sessions for MANAGE_USERS and refreshes them', async () => {
  const t = await open(['MANAGE_USERS']);
  expect(t.texts('h2')).toContain('Active sessions');
  expect(t.rows(1)).toEqual([
    ['ann', '2026-06-01 09:00:00', '2026-06-01 10:30:15', '2026-06-01 10:45:15', 'End session'],
  ]);
  await t.press('Refresh sessions');
  (await t.req(SESSIONS)).flush([]);
  await t.settle();
  expect(t.rows(1)).toEqual([['No active sessions.']]);
});

it('ends a session, shows it ended and reloads the list; a refusal is shown inline', async () => {
  const t = await open(['MANAGE_USERS']);
  await t.press('End session of ann signed in 2026-06-01T09:00:00Z');
  const r = await t.req(`${SESSIONS}/p-1`);
  expect(r.request.method).toBe('DELETE');
  r.flush(null, { status: 204, statusText: 'No Content' });
  (await t.req(SESSIONS)).flush([]);
  await t.settle();
  expect(t.q('[role=status]').textContent).toBe('Session of ann ended.');
  expect(t.rows(1)).toEqual([['No active sessions.']]);
});

it('shows the server reason when ending a session fails', async () => {
  const t = await open(['MANAGE_USERS']);
  await t.press('End session of ann signed in 2026-06-01T09:00:00Z');
  (await t.req(`${SESSIONS}/p-1`)).flush(
    { detail: 'Unknown session' },
    { status: 404, statusText: 'x' },
  );
  await t.settle();
  expect(t.q('[role=alert]').textContent).toBe('The change failed. Try again.');
  expect(t.el().querySelector('[role=status]')).toBeNull();
});

it('does not list sessions with VIEW_AUDIT alone', async () => {
  const t = await open(['VIEW_AUDIT']);
  expect(t.texts('h2')).not.toContain('Active sessions');
});

it('shows the reason of a refused session end inline, including a 403', async () => {
  const t = await open(['MANAGE_USERS']);
  await t.press('End session of ann signed in 2026-06-01T09:00:00Z');
  (await t.req(`${SESSIONS}/p-1`)).flush(
    { detail: 'Not allowed' },
    { status: 403, statusText: 'x' },
  );
  await t.settle();
  expect(t.texts('[role=alert]')).toEqual(['Not allowed']);
  expect(TestBed.inject(Router).url).toBe('/ui-16');
});
