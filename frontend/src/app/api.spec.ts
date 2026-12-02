import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from './app.routes';
import { SessionService } from './session';

// The first request each page sends.
const PAGES: [string, string][] = [
  ['/ui-02', '/api/v1/identity/developers'],
  ['/ui-03', '/api/v1/identity/developers'],
  ['/ui-04?developerId=7', '/api/v1/identity/developers/7/coverage'],
  ['/ui-05?scoreId=21', '/api/v1/competency-results/21/explanation'],
  [
    '/ui-06?developerId=7&competencyId=31',
    '/api/v1/developers/7/progression?competencyId=31&page=0&size=20',
  ],
];

async function open(url: string, permissions = ['VIEW_ASSESSMENTS']) {
  TestBed.configureTestingModule({
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const me = TestBed.inject(SessionService).load();
  ctl.expectOne('/api/v1/auth/me').flush({ username: 'u', displayName: 'U', permissions });
  await me;
  const h = await RouterTestingHarness.create();
  await h.navigateByUrl(url);
  return { h, ctl };
}

it.each(PAGES)('%s shows loading, then an error message on failure', async (url, first) => {
  const { h, ctl } = await open(url);
  expect(h.routeNativeElement!.querySelector('[role=status]')!.textContent).toBe('Loading…');
  expect(h.routeNativeElement!.querySelector('[role=alert]')).toBeNull();
  await vi.waitFor(() =>
    ctl.expectOne((r) => r.urlWithParams === first).flush(null, { status: 500, statusText: 'x' }),
  );
  await vi.waitFor(() => {
    h.detectChanges();
    expect(h.routeNativeElement!.querySelector('[role=alert]')).not.toBeNull();
  });
  expect(h.routeNativeElement!.querySelector('[role=alert]')!.textContent).toBe(
    'Could not load the data. Reload the page to try again.',
  );
  expect(h.routeNativeElement!.querySelector('[role=status]')).toBeNull();
  expect(TestBed.inject(Router).url).toBe(url);
});

it.each(PAGES)('%s goes to access-denied on 403', async (url, first) => {
  const { h, ctl } = await open(url);
  await vi.waitFor(() =>
    ctl.expectOne((r) => r.urlWithParams === first).flush(null, { status: 403, statusText: 'x' }),
  );
  await vi.waitFor(() => expect(TestBed.inject(Router).url).toBe('/access-denied'));
  expect(h.routeNativeElement!.querySelector('h1')!.textContent).toBe('Access denied');
});

it.each(PAGES)('%s needs VIEW_ASSESSMENTS', async (url) => {
  const { ctl } = await open(url, ['MANAGE_SOURCES']);
  expect(TestBed.inject(Router).url).toBe('/access-denied');
  ctl.verify();
});
