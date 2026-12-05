import { HttpClient, provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { App } from './app';
import { appConfig } from './app.config';
import { routes } from './app.routes';
import { pages } from './pages';
import { SessionService } from './session';

const ALL = [...new Set(pages.flatMap((p) => p.permission))];
const unauthorized = { status: 401, statusText: 'Unauthorized' };

function configure() {
  TestBed.configureTestingModule({
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  return TestBed.inject(HttpTestingController);
}

async function signIn(ctl: HttpTestingController, permissions: string[]) {
  const p = TestBed.inject(SessionService).load();
  ctl.expectOne('/api/v1/auth/me').flush({ username: 'ada', displayName: 'Ada L', permissions });
  await p;
}

async function setup(permissions = ALL) {
  const ctl = configure();
  await signIn(ctl, permissions);
  const fixture = TestBed.createComponent(App);
  await TestBed.inject(Router).navigateByUrl('/');
  fixture.detectChanges();
  await fixture.whenStable();
  return { fixture, ctl };
}

it('renders landmarks, brand and the advisory label', async () => {
  const el: HTMLElement = (await setup()).fixture.nativeElement;
  expect(el.querySelector('header')?.textContent).toContain('Skill Matrix Generator');
  expect(el.querySelector('header')?.textContent).toContain(
    'Evidence-based engineering advisory; does not measure all dimensions of professional performance.',
  );
  expect(el.querySelector('nav')?.getAttribute('aria-label')).toBe('Main');
  expect(el.querySelector('main#main')).not.toBeNull();
});

it('lists every page in the nav and lands on UI-02', async () => {
  const { fixture } = await setup();
  const links = Array.from<HTMLAnchorElement>(fixture.nativeElement.querySelectorAll('nav a'));
  expect(links.map((a) => a.textContent)).toEqual(pages.map((p) => `${p.id} ${p.title}`));
  expect(links.map((a) => a.getAttribute('href'))).toEqual(pages.map((p) => `/${p.path}`));
  expect(fixture.nativeElement.querySelector('main h1').textContent).toBe('Management overview');
  await TestBed.inject(Router).navigateByUrl('/ui-02');
  fixture.detectChanges();
  expect(links[0].classList).toContain('active');
  expect(links[0].getAttribute('aria-current')).toBe('page');
  expect(links[1].classList).not.toContain('active');
  expect(fixture.nativeElement.querySelector('main h1').textContent).toBe('Management overview');
});

it('filters nav items by permission', async () => {
  const { fixture } = await setup(['VIEW_ASSESSMENTS']);
  const links = Array.from<HTMLAnchorElement>(fixture.nativeElement.querySelectorAll('nav a'));
  expect(links.map((a) => a.textContent)).toEqual(
    pages.filter((p) => p.permission.includes('VIEW_ASSESSMENTS')).map((p) => `${p.id} ${p.title}`),
  );
});

it('shows the user and no nav while signed out', async () => {
  const ctl = configure();
  const fixture = TestBed.createComponent(App);
  fixture.detectChanges();
  expect(fixture.nativeElement.querySelectorAll('nav a')).toHaveLength(0);
  expect(fixture.nativeElement.querySelector('header button')).toBeNull();
  await signIn(ctl, ALL);
  fixture.detectChanges();
  expect(fixture.nativeElement.querySelector('header').textContent).toContain('Ada L');
});

it('signs out: posts logout, clears the session and shows login', async () => {
  const { fixture, ctl } = await setup();
  fixture.nativeElement.querySelector('header button').click();
  ctl.expectOne('/api/v1/auth/logout').flush(null);
  await fixture.whenStable();
  fixture.detectChanges();
  expect(TestBed.inject(Router).url).toBe('/login');
  expect(TestBed.inject(SessionService).user()).toBeNull();
  expect(fixture.nativeElement.querySelector('header button')).toBeNull();
});

it('shows an alert and stays signed in when server logout fails', async () => {
  const { fixture, ctl } = await setup();
  expect(fixture.nativeElement.querySelector('[role=alert]')).toBeNull();
  fixture.nativeElement.querySelector('header button').click();
  ctl.expectOne('/api/v1/auth/logout').flush(null, { status: 500, statusText: 'x' });
  await fixture.whenStable();
  fixture.detectChanges();
  expect(fixture.nativeElement.querySelector('[role=alert]').textContent).toContain(
    'Sign-out failed',
  );
  expect(TestBed.inject(Router).url).toBe('/');
  expect(TestBed.inject(SessionService).user()).not.toBeNull();
  fixture.nativeElement.querySelector('header button').click();
  ctl.expectOne('/api/v1/auth/logout').flush(null);
  await fixture.whenStable();
  fixture.detectChanges();
  expect(fixture.nativeElement.querySelector('[role=alert]')).toBeNull();
});

it('skip link focuses main without navigating', async () => {
  const { fixture } = await setup();
  const skip: HTMLAnchorElement = fixture.nativeElement.querySelector('a.skip');
  const ev = new MouseEvent('click', { cancelable: true });
  skip.dispatchEvent(ev);
  expect(ev.defaultPrevented).toBe(true);
  expect(document.activeElement).toBe(fixture.nativeElement.querySelector('main'));
});

it('routes login to the sign-in form and every page to its built component', async () => {
  const ctl = configure();
  await signIn(ctl, ALL);
  const h = await RouterTestingHarness.create();
  await h.navigateByUrl('/login');
  expect(h.routeNativeElement?.querySelector('h1')?.textContent).toBe('Sign in');
  expect(routes.filter((r) => !r.component)).toEqual([]);
  expect(routes.find((r) => r.path === 'ui-15')?.title).toBe('Reports and exports (UI-15)');
  await h.navigateByUrl('/ui-15');
  expect(h.routeNativeElement?.querySelector('h1')?.textContent).toBe('Reports and exports');
});

it('sends signed-out visitors to login with the return URL', async () => {
  const ctl = configure();
  const h = await RouterTestingHarness.create();
  const nav = h.navigateByUrl('/ui-03');
  await vi.waitFor(() => ctl.expectOne('/api/v1/auth/me').flush(null, unauthorized));
  await nav;
  expect(TestBed.inject(Router).url).toBe('/login?returnUrl=%2Fui-03');
});

it.each(['MANAGE_USERS', 'VIEW_AUDIT'])(
  'opens UI-16 with just %s and shows it in the nav',
  async (code) => {
    const ctl = configure();
    await signIn(ctl, [code]);
    const fixture = TestBed.createComponent(App);
    const h = await RouterTestingHarness.create();
    await h.navigateByUrl('/ui-16');
    fixture.detectChanges();
    expect(TestBed.inject(Router).url).toBe('/ui-16');
    expect(
      Array.from(fixture.nativeElement.querySelectorAll('nav a')).map(
        (a) => (a as Element).textContent,
      ),
    ).toEqual(['UI-16 Users/roles/audit']);
  },
);

it('blocks a page the user lacks permission for', async () => {
  const ctl = configure();
  await signIn(ctl, ['VIEW_ASSESSMENTS']);
  const h = await RouterTestingHarness.create();
  await h.navigateByUrl('/ui-16');
  expect(TestBed.inject(Router).url).toBe('/access-denied');
  expect(h.routeNativeElement?.querySelector('h1')?.textContent).toBe('Access denied');
});

it('requires sign-in for the access-denied page', async () => {
  const ctl = configure();
  const h = await RouterTestingHarness.create();
  const nav = h.navigateByUrl('/access-denied');
  await vi.waitFor(() => ctl.expectOne('/api/v1/auth/me').flush(null, unauthorized));
  await nav;
  expect(TestBed.inject(Router).url).toBe('/login?returnUrl=%2Faccess-denied');
});

it('titles the login and access-denied routes', () => {
  expect(routes.slice(0, 2).map((r) => r.title)).toEqual(['Sign in (UI-01)', 'Access denied']);
});

it('guards every page route with its permission', () => {
  const guarded = routes.filter((r) => r.canActivate);
  expect(guarded).toHaveLength(pages.length + 2);
  guarded.forEach((r) => expect(r.canActivate).toHaveLength(1));
});

it('wires request-id, credentials and XSRF into the app config', () => {
  document.cookie = 'XSRF-TOKEN=tok123';
  try {
    TestBed.configureTestingModule({
      providers: [...appConfig.providers, provideHttpClientTesting()],
    });
    TestBed.inject(HttpClient).post('/x', {}).subscribe();
    const { request } = TestBed.inject(HttpTestingController).expectOne('/x');
    expect(request.headers.has('X-Request-Id')).toBe(true);
    expect(request.withCredentials).toBe(true);
    expect(request.headers.get('X-XSRF-TOKEN')).toBe('tok123');
  } finally {
    document.cookie = 'XSRF-TOKEN=; expires=Thu, 01 Jan 1970 00:00:00 GMT';
  }
});
