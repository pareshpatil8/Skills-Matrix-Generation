import { HttpClient, provideHttpClient, withInterceptors } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { authInterceptor } from './auth.interceptor';
import { SessionService } from './session';

async function setup() {
  TestBed.configureTestingModule({
    providers: [
      provideRouter([{ path: '**', children: [] }]),
      provideHttpClient(withInterceptors([authInterceptor])),
      provideHttpClientTesting(),
    ],
  });
  const router = TestBed.inject(Router);
  await router.navigateByUrl('/ui-03');
  const ctl = TestBed.inject(HttpTestingController);
  const s = TestBed.inject(SessionService);
  const load = s.load();
  ctl.expectOne('/api/v1/auth/me').flush({ username: 'a', displayName: 'A', permissions: [] });
  await load;
  return { router, ctl, s, http: TestBed.inject(HttpClient) };
}

it('sends credentials and passes successes through', async () => {
  const { ctl, http } = await setup();
  let body: unknown;
  http.get('/api/x').subscribe((b) => (body = b));
  const req = ctl.expectOne('/api/x');
  expect(req.request.withCredentials).toBe(true);
  req.flush({ ok: 1 });
  expect(body).toEqual({ ok: 1 });
});

it('on 401 clears the session, goes to login with the return URL and rethrows', async () => {
  const { router, ctl, s, http } = await setup();
  let status = 0;
  http.get('/api/x').subscribe({ error: (e) => (status = e.status) });
  ctl.expectOne('/api/x').flush(null, { status: 401, statusText: 'Unauthorized' });
  await vi.waitFor(() => expect(router.url).toBe('/login?returnUrl=%2Fui-03'));
  expect(s.user()).toBeNull();
  expect(status).toBe(401);
});

it('on 403 shows access denied, keeps the session and rethrows', async () => {
  const { router, ctl, s, http } = await setup();
  let status = 0;
  http.get('/api/x').subscribe({ error: (e) => (status = e.status) });
  ctl.expectOne('/api/x').flush(null, { status: 403, statusText: 'Forbidden' });
  await vi.waitFor(() => expect(router.url).toBe('/access-denied'));
  expect(s.user()).not.toBeNull();
  expect(status).toBe(403);
});

it('leaves other errors alone', async () => {
  const { router, ctl, s, http } = await setup();
  http.get('/api/x').subscribe({ error: () => undefined });
  ctl.expectOne('/api/x').flush(null, { status: 500, statusText: 'x' });
  await new Promise((r) => setTimeout(r));
  expect(router.url).toBe('/ui-03');
  expect(s.user()).not.toBeNull();
});

it.each([401, 403])('does not redirect for auth endpoints (%s)', async (code) => {
  const { router, ctl, s, http } = await setup();
  http.post('/api/v1/auth/login', {}).subscribe({ error: () => undefined });
  ctl.expectOne('/api/v1/auth/login').flush(null, { status: code, statusText: 'x' });
  expect(router.url).toBe('/ui-03');
  expect(s.user()).not.toBeNull();
});
