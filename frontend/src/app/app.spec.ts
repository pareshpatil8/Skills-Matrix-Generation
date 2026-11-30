import { HttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { authGuard } from './auth.guard';
import { Location } from '@angular/common';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { App } from './app';
import { routes } from './app.routes';
import { appConfig } from './app.config';
import { pages } from './pages';

async function setup() {
  TestBed.configureTestingModule({ providers: [provideRouter(routes)] });
  const fixture = TestBed.createComponent(App);
  await TestBed.inject(Router).navigateByUrl('/');
  fixture.detectChanges();
  await fixture.whenStable();
  return fixture;
}



it('renders landmarks, brand and the advisory label', async () => {
  const el: HTMLElement = (await setup()).nativeElement;
  expect(el.querySelector('header')?.textContent).toContain('Skill Matrix Generator');
  expect(el.querySelector('header')?.textContent).toContain(
    'Evidence-based engineering advisory; does not measure all dimensions of professional performance.',
  );
  expect(el.querySelector('nav')?.getAttribute('aria-label')).toBe('Main');
  expect(el.querySelector('main#main')).not.toBeNull();
});

it('lists every page in the nav and lands on UI-02', async () => {
  const fixture = await setup();
  const links = Array.from<HTMLAnchorElement>(fixture.nativeElement.querySelectorAll('nav a'));
  expect(links.map((a) => a.textContent)).toEqual(pages.map((p) => `${p.id} ${p.title}`));
  expect(links.map((a) => a.getAttribute('href'))).toEqual(pages.map((p) => `/${p.path}`));
  expect(fixture.nativeElement.querySelector('main h1').textContent).toBe('Management overview (UI-02)');
  await TestBed.inject(Router).navigateByUrl('/ui-02');
  fixture.detectChanges();
  expect(links[0].classList).toContain('active');
  expect(links[0].getAttribute('aria-current')).toBe('page');
  expect(links[1].classList).not.toContain('active');
  expect(fixture.nativeElement.querySelector('main h1').textContent).toBe('Management overview (UI-02)');
});

it('skip link focuses main without navigating', async () => {
  const fixture = await setup();
  const skip: HTMLAnchorElement = fixture.nativeElement.querySelector('a.skip');
  const ev = new MouseEvent('click', { cancelable: true });
  skip.dispatchEvent(ev);
  expect(ev.defaultPrevented).toBe(true);
  expect(document.activeElement).toBe(fixture.nativeElement.querySelector('main'));
});

it('routes login and each page to the placeholder', async () => {
  TestBed.configureTestingModule({ providers: [provideRouter(routes)] });
  const h = await RouterTestingHarness.create();
  const login = await h.navigateByUrl('/login');
  expect(login).toBeDefined();
  expect(h.routeNativeElement?.textContent).toContain('Sign in (UI-01)');
  expect(h.routeNativeElement?.textContent).toContain('This page is not yet available.');
  await h.navigateByUrl('/ui-17');
  expect(h.routeNativeElement?.querySelector('h1')?.textContent).toBe('Pilot validation workspace (UI-17)');
});

it('serves login on its own path and guards every page route', async () => {
  TestBed.configureTestingModule({ providers: [provideRouter(routes)] });
  const h = await RouterTestingHarness.create();
  await h.navigateByUrl('/login');
  expect(TestBed.inject(Location).path()).toBe('/login');
  const guarded = routes.filter((r) => r.canActivate);
  expect(guarded).toHaveLength(pages.length + 1);
  guarded.forEach((r) => expect(r.canActivate).toEqual([authGuard]));
});

it('wires the request-id interceptor into the app config', () => {
  TestBed.configureTestingModule({ providers: [...appConfig.providers, provideHttpClientTesting()] });
  TestBed.inject(HttpClient).get('/x').subscribe();
  expect(TestBed.inject(HttpTestingController).expectOne('/x').request.headers.has('X-Request-Id')).toBe(true);
});
