import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from './app.routes';
import { SessionService } from './session';

const DEVS = [
  {
    id: 1,
    gitlabUserId: 11,
    username: 'ada',
    displayName: 'Ada Lovelace',
    status: 'ACTIVE',
    mergedIntoId: null,
  },
  {
    id: 2,
    gitlabUserId: 12,
    username: 'bobby',
    displayName: 'Robert',
    status: 'MERGED',
    mergedIntoId: 1,
  },
  {
    id: 3,
    gitlabUserId: 13,
    username: 'cy',
    displayName: 'Cy',
    status: 'ACTIVE',
    mergedIntoId: null,
  },
];

async function open() {
  TestBed.configureTestingModule({
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const me = TestBed.inject(SessionService).load();
  ctl
    .expectOne('/api/v1/auth/me')
    .flush({ username: 'u', displayName: 'U', permissions: ['VIEW_ASSESSMENTS'] });
  await me;
  const h = await RouterTestingHarness.create('/ui-03');
  const el = () => h.routeNativeElement!;
  const settle = async () => {
    await h.fixture.whenStable();
    h.detectChanges();
  };
  const flush = async (url: string, body: object | null) => {
    await vi.waitFor(() => ctl.expectOne((r) => r.urlWithParams === url).flush(body));
    await settle();
  };
  expect(el().querySelectorAll('tbody th')).toHaveLength(0);
  expect(el().querySelectorAll('option')).toHaveLength(1);
  await flush('/api/v1/identity/developers', DEVS);
  await flush('/api/v1/teams', [
    { id: 4, name: 'Core' },
    { id: 5, name: 'Edge' },
  ]);
  await flush('/api/v1/identity/coverage', {
    unattributableContributions: 7,
    unverifiedAliases: 8,
  });
  await flush('/api/v1/developer-roles', [
    { developerId: 1, roleCode: 'SENIOR' },
    { developerId: 3, roleCode: 'LEAD' },
  ]);
  const names = () => [...el().querySelectorAll('tbody th')].map((c) => c.textContent!.trim());
  const search = async (v: string) => {
    const i = el().querySelector<HTMLInputElement>('#dir-q')!;
    i.value = v;
    i.dispatchEvent(new Event('input'));
    await settle();
  };
  const team = async (v: string) => {
    const s = el().querySelector<HTMLSelectElement>('#dir-team')!;
    s.value = v;
    s.dispatchEvent(new Event('change'));
    await settle();
  };
  return { h, ctl, el, flush, names, search, team };
}

it('lists developers with mapping status, coverage and profile links', async () => {
  const t = await open();
  t.ctl.verify();
  expect(t.el().querySelector('h1')!.textContent).toBe('Developer directory');
  expect(t.el().textContent).toContain(
    'Identity coverage: 7 contributions not attributed to a developer, 8 aliases awaiting verification.',
  );
  expect(t.el().querySelector('label[for=dir-q]')!.textContent).toBe('Search by name');
  expect(t.el().querySelector('label[for=dir-team]')!.textContent).toBe('Team');
  expect([...t.el().querySelectorAll('option')].map((o) => [o.value, o.textContent])).toEqual([
    ['', 'All teams'],
    ['4', 'Core'],
    ['5', 'Edge'],
  ]);
  expect(t.el().querySelector('caption')!.textContent!.trim()).toBe('Developers (3)');
  const rows = [...t.el().querySelectorAll('tbody tr')].map((r) =>
    [...r.children].map((c) => c.textContent!.trim()),
  );
  expect(rows).toEqual([
    ['Ada Lovelace', 'ada', '11', 'SENIOR', 'ACTIVE'],
    ['Robert', 'bobby', '12', 'No role assigned', 'MERGED: merged into #1'],
    ['Cy', 'cy', '13', 'LEAD', 'ACTIVE'],
  ]);
  expect(t.el().querySelector('tbody a')!.getAttribute('href')).toBe('/ui-04?developerId=1');
});

it('searches display names and usernames, case-insensitive and trimmed', async () => {
  const t = await open();
  await t.search(' aDA ');
  expect(t.names()).toEqual(['Ada Lovelace']);
  await t.search('BOBBY');
  expect(t.names()).toEqual(['Robert']);
  await t.search('zzz');
  expect(t.el().querySelector('tbody')!.textContent!.trim()).toBe('No developers match.');
  await t.search('');
  expect(t.names()).toHaveLength(3);
});

it('filters by team members and back to all teams', async () => {
  const t = await open();
  await t.team('4');
  await t.flush('/api/v1/teams/4/members', [{ developerId: 1 }, { developerId: 3 }]);
  expect(t.names()).toEqual(['Ada Lovelace', 'Cy']);
  await t.search('cy');
  expect(t.names()).toEqual(['Cy']);
  await t.team('');
  t.ctl.verify();
  expect(t.names()).toEqual(['Cy']);
  await t.search('');
  expect(t.names()).toHaveLength(3);
});
