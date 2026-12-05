import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { LoginPage } from './login-page';

const GENERIC = 'Sign-in failed. Check your username and password and try again.';

async function setup(url = '/login', prime = true) {
  TestBed.configureTestingModule({
    providers: [
      provideRouter([
        { path: 'login', component: LoginPage },
        { path: '**', children: [] },
      ]),
      provideHttpClient(),
      provideHttpClientTesting(),
    ],
  });
  const h = await RouterTestingHarness.create(url);
  if (prime)
    TestBed.inject(HttpTestingController)
      .expectOne('/api/v1/auth/me')
      .flush(null, { status: 401, statusText: 'Unauthorized' });
  const el: HTMLElement = h.routeNativeElement as HTMLElement;
  const q = <T extends HTMLElement>(sel: string) => el.querySelector<T>(sel);
  const fill = (u: string, p: string) => {
    q<HTMLInputElement>('#username')!.value = u;
    q<HTMLInputElement>('#username')!.dispatchEvent(new Event('input'));
    q<HTMLInputElement>('#password')!.value = p;
    q<HTMLInputElement>('#password')!.dispatchEvent(new Event('input'));
  };
  const submit = () => {
    q<HTMLFormElement>('form')!.dispatchEvent(new Event('submit'));
    h.detectChanges();
  };
  return {
    h,
    el,
    q,
    fill,
    submit,
    ctl: TestBed.inject(HttpTestingController),
    router: TestBed.inject(Router),
  };
}

const ME = { username: 'a', displayName: 'A', permissions: [] };

async function signIn(t: Awaited<ReturnType<typeof setup>>) {
  t.fill('ada', 'pw');
  t.submit();
  const login = t.ctl.expectOne('/api/v1/auth/login');
  expect(login.request.body).toEqual({ username: 'ada', password: 'pw' });
  login.flush({});
  await vi.waitFor(() => t.ctl.expectOne('/api/v1/auth/me').flush(ME));
}

it('renders labelled, constrained fields and no error initially', async () => {
  const { el, q } = await setup();
  expect(el.querySelector('h1')?.textContent).toBe('Sign in');
  expect(q('label[for=username]')?.textContent).toBe('Username');
  expect(q('label[for=password]')?.textContent).toBe('Password');
  expect(q('#username')?.getAttribute('autocomplete')).toBe('username');
  expect(q('#username')?.getAttribute('maxlength')).toBe('100');
  expect(q('#password')?.getAttribute('type')).toBe('password');
  expect(q('#password')?.getAttribute('autocomplete')).toBe('current-password');
  expect(q('#password')?.getAttribute('maxlength')).toBe('128');
  expect(el.querySelector('[role=alert]')).toBeNull();
  expect(q<HTMLButtonElement>('button')?.disabled).toBe(false);
  expect(q('#username')?.getAttribute('aria-invalid')).toBe('false');
  expect(q('#username')?.hasAttribute('aria-describedby')).toBe(false);
});

it('blocks an empty submit and shows accessible field errors', async () => {
  const { q, submit, ctl } = await setup();
  submit();
  ctl.expectNone('/api/v1/auth/login');
  expect(q('#username-error')?.textContent).toBe('Enter your username.');
  expect(q('#password-error')?.textContent).toBe('Enter your password.');
  expect(q('#username-error')?.getAttribute('role')).toBe('alert');
  expect(q('#username')?.getAttribute('aria-invalid')).toBe('true');
  expect(q('#username')?.getAttribute('aria-describedby')).toBe('username-error');
  expect(q('#password')?.getAttribute('aria-invalid')).toBe('true');
  expect(q('#password')?.getAttribute('aria-describedby')).toBe('password-error');
});

it('shows only the error of the empty field', async () => {
  const { q, fill, submit } = await setup();
  fill('ada', '');
  submit();
  expect(q('#username-error')).toBeNull();
  expect(q('#password-error')).not.toBeNull();
});

it('signs in and goes to the requested page', async () => {
  const t = await setup('/login?returnUrl=%2Fui-03%3Fx%3D1');
  await signIn(t);
  await vi.waitFor(() => expect(t.router.url).toBe('/ui-03?x=1'));
});

it('goes to the landing page without a return URL', async () => {
  const t = await setup();
  await signIn(t);
  await vi.waitFor(() => expect(t.router.url).toBe('/ui-02'));
});

it.each(['https://evil.example/x', '//evil.example', '/\\evil.example', 'ui-03'])(
  'ignores the unsafe return URL %s',
  async (u) => {
    const t = await setup(`/login?returnUrl=${encodeURIComponent(u)}`);
    await signIn(t);
    await vi.waitFor(() => expect(t.router.url).toBe('/ui-02'));
  },
);

it('shows one generic error for a rejected login and re-enables the button', async () => {
  const t = await setup();
  t.fill('ada', 'bad');
  t.submit();
  expect(t.q<HTMLButtonElement>('button')!.disabled).toBe(true);
  t.ctl.expectOne('/api/v1/auth/login').flush(null, { status: 401, statusText: 'Unauthorized' });
  await vi.waitFor(() => {
    t.h.detectChanges();
    expect(t.q('#login-error')?.textContent?.trim()).toBe(GENERIC);
  });
  expect(t.q('#login-error')?.getAttribute('role')).toBe('alert');
  expect(t.q<HTMLButtonElement>('button')!.disabled).toBe(false);
  expect(t.router.url).toBe('/login');
});

it('shows the same message for server errors and clears it after a later success', async () => {
  const t = await setup();
  t.fill('ada', 'pw');
  t.submit();
  t.ctl.expectOne('/api/v1/auth/login').flush(null, { status: 500, statusText: 'x' });
  await vi.waitFor(() => {
    t.h.detectChanges();
    expect(t.q('#login-error')?.textContent?.trim()).toBe(GENERIC);
  });
  t.submit();
  t.ctl.expectOne('/api/v1/auth/login').flush({});
  await vi.waitFor(() => t.ctl.expectOne('/api/v1/auth/me').flush(ME));
  await vi.waitFor(() => expect(t.router.url).toBe('/ui-02'));
});

it('primes the XSRF cookie with GET /me on open, tolerating 401', async () => {
  const ctl = (await setup()).ctl;
  ctl.verify();
});

it('re-primes and retries once when the first login gets a CSRF 403', async () => {
  const t = await setup();
  t.fill('ada', 'pw');
  t.submit();
  t.ctl.expectOne('/api/v1/auth/login').flush(null, { status: 403, statusText: 'Forbidden' });
  await vi.waitFor(() =>
    t.ctl.expectOne('/api/v1/auth/me').flush(null, { status: 401, statusText: 'Unauthorized' }),
  );
  await vi.waitFor(() => t.ctl.expectOne('/api/v1/auth/login').flush({}));
  await vi.waitFor(() => t.ctl.expectOne('/api/v1/auth/me').flush(ME));
  await vi.waitFor(() => expect(t.router.url).toBe('/ui-02'));
});
