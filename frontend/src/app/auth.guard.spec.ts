import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import {
  ActivatedRouteSnapshot,
  CanActivateFn,
  provideRouter,
  Router,
  RouterStateSnapshot,
  UrlTree,
} from '@angular/router';
import { authGuard, permissionGuard } from './auth.guard';

const state = { url: '/ui-03?x=1' } as RouterStateSnapshot;
const route = {} as ActivatedRouteSnapshot;
const me = (permissions: string[]) => ({ username: 'a', displayName: 'A', permissions });

function setup() {
  TestBed.configureTestingModule({
    providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()],
  });
  return TestBed.inject(HttpTestingController);
}
const run = (g: CanActivateFn) =>
  TestBed.runInInjectionContext(() => g(route, state)) as Promise<boolean | UrlTree>;
const serialize = (t: unknown) => TestBed.inject(Router).serializeUrl(t as UrlTree);

it('authGuard loads the session once, then allows', async () => {
  const ctl = setup();
  const p = run(authGuard);
  ctl.expectOne('/api/v1/auth/me').flush(me([]));
  expect(await p).toBe(true);
  expect(await run(authGuard)).toBe(true);
  ctl.expectNone('/api/v1/auth/me');
});

it('authGuard redirects to login keeping the return URL', async () => {
  const ctl = setup();
  const p = run(authGuard);
  ctl.expectOne('/api/v1/auth/me').flush(null, { status: 401, statusText: 'Unauthorized' });
  expect(serialize(await p)).toBe('/login?returnUrl=%2Fui-03%3Fx%3D1');
});

it('permissionGuard allows a user holding the permission', async () => {
  const ctl = setup();
  const p = run(permissionGuard('VIEW_AUDIT'));
  ctl.expectOne('/api/v1/auth/me').flush(me(['VIEW_AUDIT']));
  expect(await p).toBe(true);
});

it('permissionGuard is any-of', async () => {
  const ctl = setup();
  const p = run(permissionGuard('MANAGE_USERS', 'VIEW_AUDIT'));
  ctl.expectOne('/api/v1/auth/me').flush(me(['VIEW_AUDIT']));
  expect(await p).toBe(true);
});

it('permissionGuard sends a user lacking the permission to access-denied', async () => {
  const ctl = setup();
  const p = run(permissionGuard('VIEW_AUDIT'));
  ctl.expectOne('/api/v1/auth/me').flush(me(['OTHER']));
  expect(serialize(await p)).toBe('/access-denied');
});

it('permissionGuard sends an unauthenticated user to login', async () => {
  const ctl = setup();
  const p = run(permissionGuard('VIEW_AUDIT'));
  ctl.expectOne('/api/v1/auth/me').flush(null, { status: 401, statusText: 'Unauthorized' });
  expect(serialize(await p)).toBe('/login?returnUrl=%2Fui-03%3Fx%3D1');
});
