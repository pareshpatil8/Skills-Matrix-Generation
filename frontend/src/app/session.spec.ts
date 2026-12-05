import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { SessionService } from './session';

const ME = { username: 'ada', displayName: 'Ada', permissions: ['VIEW_AUDIT'] };

function setup() {
  TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
  return { s: TestBed.inject(SessionService), ctl: TestBed.inject(HttpTestingController) };
}

it('starts signed out with no permissions', () => {
  const { s } = setup();
  expect(s.user()).toBeNull();
  expect(s.permissions()).toEqual([]);
  expect(s.can(['VIEW_AUDIT'])).toBe(false);
});

it('load() stores the user and permissions', async () => {
  const { s, ctl } = setup();
  const p = s.load();
  const req = ctl.expectOne('/api/v1/auth/me');
  expect(req.request.method).toBe('GET');
  req.flush(ME);
  expect(await p).toBe(true);
  expect(s.user()).toEqual(ME);
  expect(s.permissions()).toEqual(['VIEW_AUDIT']);
  expect(s.can(['VIEW_AUDIT'])).toBe(true);
  expect(s.can(['MANAGE_USERS'])).toBe(false);
  expect(s.can(['MANAGE_USERS', 'VIEW_AUDIT'])).toBe(true);
  expect(s.can([])).toBe(false);
});

it('load() clears the session when /me fails', async () => {
  const { s, ctl } = setup();
  const ok = s.load();
  ctl.expectOne('/api/v1/auth/me').flush(ME);
  await ok;
  const p = s.load();
  ctl.expectOne('/api/v1/auth/me').flush(null, { status: 401, statusText: 'Unauthorized' });
  expect(await p).toBe(false);
  expect(s.user()).toBeNull();
});

it('login() posts credentials then loads the session', async () => {
  const { s, ctl } = setup();
  const p = s.login('ada', 'pw');
  const req = ctl.expectOne('/api/v1/auth/login');
  expect(req.request.method).toBe('POST');
  expect(req.request.body).toEqual({ username: 'ada', password: 'pw' });
  req.flush({});
  await vi.waitFor(() => ctl.expectOne('/api/v1/auth/me').flush(ME));
  expect(await p).toBe(true);
  expect(s.user()).toEqual(ME);
});

it('login() returns false on a rejected login without loading /me', async () => {
  const { s, ctl } = setup();
  const p = s.login('ada', 'bad');
  ctl.expectOne('/api/v1/auth/login').flush(null, { status: 401, statusText: 'Unauthorized' });
  expect(await p).toBe(false);
  ctl.expectNone('/api/v1/auth/me');
});

it('login() returns false when the session cannot be loaded afterwards', async () => {
  const { s, ctl } = setup();
  const p = s.login('ada', 'pw');
  ctl.expectOne('/api/v1/auth/login').flush({});
  await vi.waitFor(() =>
    ctl.expectOne('/api/v1/auth/me').flush(null, { status: 500, statusText: 'x' }),
  );
  expect(await p).toBe(false);
});

it('login() retries once after a 403, then loads the session', async () => {
  const { s, ctl } = setup();
  const p = s.login('ada', 'pw');
  ctl.expectOne('/api/v1/auth/login').flush(null, { status: 403, statusText: 'Forbidden' });
  await vi.waitFor(() =>
    ctl.expectOne('/api/v1/auth/me').flush(null, { status: 401, statusText: 'x' }),
  );
  await vi.waitFor(() => ctl.expectOne('/api/v1/auth/login').flush({}));
  await vi.waitFor(() => ctl.expectOne('/api/v1/auth/me').flush(ME));
  expect(await p).toBe(true);
});

it('login() gives up when the retry is also refused', async () => {
  const { s, ctl } = setup();
  const p = s.login('ada', 'pw');
  ctl.expectOne('/api/v1/auth/login').flush(null, { status: 403, statusText: 'Forbidden' });
  await vi.waitFor(() =>
    ctl.expectOne('/api/v1/auth/me').flush(null, { status: 401, statusText: 'x' }),
  );
  await vi.waitFor(() =>
    ctl.expectOne('/api/v1/auth/login').flush(null, { status: 403, statusText: 'Forbidden' }),
  );
  expect(await p).toBe(false);
  ctl.expectNone('/api/v1/auth/me');
});

it('logout() posts and clears the session on success', async () => {
  const { s, ctl } = setup();
  const l = s.load();
  ctl.expectOne('/api/v1/auth/me').flush(ME);
  await l;
  const p = s.logout();
  const req = ctl.expectOne('/api/v1/auth/logout');
  expect(req.request.method).toBe('POST');
  req.flush(null);
  expect(await p).toBe(true);
  expect(s.user()).toBeNull();
});

it('logout() keeps the session and returns false when the server call fails', async () => {
  const { s, ctl } = setup();
  const l = s.load();
  ctl.expectOne('/api/v1/auth/me').flush(ME);
  await l;
  const p = s.logout();
  ctl.expectOne('/api/v1/auth/logout').flush(null, { status: 500, statusText: 'x' });
  expect(await p).toBe(false);
  expect(s.user()).toEqual(ME);
});

it('keeps nothing in web storage', async () => {
  const { s, ctl } = setup();
  const p = s.load();
  ctl.expectOne('/api/v1/auth/me').flush(ME);
  await p;
  expect(localStorage.length + sessionStorage.length).toBe(0);
});
