import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from './app.routes';
import { SessionService } from './session';

const CELL = (o: Record<string, unknown> = {}) => ({
  competencyId: 1,
  scoreId: 9,
  proficiency: 8,
  eci: 80,
  evidenceState: 'VERIFIED',
  lowEci: false,
  ...o,
});
const PAGE = (items: unknown[], total = items.length, page = 0) => ({
  items,
  total,
  page,
  size: 50,
});
const STAFF = (candidates: object) => ({ lowEciThreshold: 55, candidates, unknownEvidence: 4 });
const PRIORITY = (o: Record<string, unknown>) => ({
  competencyId: 1,
  competency: 'JAVA',
  targeted: 4,
  below: 2,
  unknown: 0,
  meanGap: 1.5,
  priority: 3,
  mixed: false,
  ...o,
});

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
  const h = await RouterTestingHarness.create('/ui-08');
  const el = () => h.routeNativeElement!;
  const settle = async () => {
    await h.fixture.whenStable();
    h.detectChanges();
  };
  const flush = async (u: string, body: object | null) => {
    await vi.waitFor(() => ctl.expectOne((r) => r.urlWithParams === u).flush(body));
    await settle();
  };
  const check = async (n: number) => {
    el().querySelectorAll<HTMLInputElement>('input[type=checkbox]')[n].click();
    await settle();
  };
  const find = async (min?: string) => {
    if (min !== undefined) el().querySelector<HTMLInputElement>('#st-min')!.value = min;
    el().querySelector<HTMLButtonElement>('button[type=submit]')!.click();
    await settle();
  };
  const team = async (v: string) => {
    const s = el().querySelector<HTMLSelectElement>('#st-team')!;
    s.value = v;
    s.dispatchEvent(new Event('change'));
    await settle();
  };
  const rows = (table: number) =>
    [...el().querySelectorAll('table')[table].querySelectorAll('tbody tr')].map((r) =>
      [...r.children].map((c) => c.textContent!.replace(/\s+/g, ' ').trim()),
    );
  expect(el().querySelectorAll('fieldset label, #st-team option')).toHaveLength(1);
  expect(el().querySelector('[role=alert]')).toBeNull();
  await flush('/api/v1/competencies', [
    { id: 1, code: 'JAVA' },
    { id: 2, code: 'SQL' },
    { id: 3, code: 'GO' },
  ]);
  await flush('/api/v1/teams', [{ id: 4, name: 'Core' }]);
  return { ctl, el, flush, check, find, team, rows };
}

it('states that decisions stay human and offers competencies, level and teams', async () => {
  const t = await open();
  t.ctl.verify();
  expect(t.el().querySelector('h1')!.textContent).toBe('Staffing/training insights');
  expect(t.el().querySelector('aside[role=note]')!.textContent).toContain(
    'incomplete coverage, not low proficiency',
  );
  expect(t.el().textContent).toContain(
    'Assignments remain a human decision and no one is excluded automatically.',
  );
  expect(t.el().querySelector('legend')!.textContent).toBe('Competencies');
  expect([...t.el().querySelectorAll('fieldset label')].map((l) => l.textContent!.trim())).toEqual([
    'JAVA',
    'SQL',
    'GO',
  ]);
  expect(t.el().querySelector('label[for=st-min]')!.textContent).toBe('Minimum level (0 to 10)');
  expect(t.el().querySelector<HTMLInputElement>('#st-min')!.value).toBe('5');
  expect([...t.el().querySelectorAll('#st-team option')].map((o) => o.textContent)).toEqual([
    'Choose a team',
    'Core',
  ]);
  expect(t.el().querySelector('table')).toBeNull();
});

it('needs a competency, then lists explainable matches with the verify flag and evidence links', async () => {
  const t = await open();
  await t.find();
  t.ctl.verify();
  expect(t.el().querySelector('[role=alert]')!.textContent).toBe('Choose at least one competency.');
  await t.check(0);
  await t.check(2);
  await t.check(1);
  await t.check(1);
  await t.find('6');
  expect(t.el().querySelector('[role=alert]')).toBeNull();
  await t.flush(
    '/api/v1/staffing-insights?competencyIds=1,3&minLevel=6&page=0&size=50',
    STAFF(
      PAGE([
        {
          developerId: 1,
          displayName: 'Ada',
          requested: 2,
          matches: [
            { competency: 'JAVA', result: CELL() },
            { competency: 'GO', result: CELL({ scoreId: 10, eci: 30, lowEci: true }) },
          ],
        },
      ]),
    ),
  );
  t.ctl.verify();
  expect(t.el().querySelector('caption')!.textContent!.trim()).toBe(
    'Candidates, listed by name (not ranked)',
  );
  expect(t.rows(0)).toEqual([
    [
      'Ada',
      '2 of 2 competencies',
      'JAVA: ■ 8/10, ECI 80 Evidence for JAVA GO: ▨ 8/10, ECI 30, low ECI (< 55). Verify before a high-impact assignment. Evidence for GO',
    ],
  ]);
  expect(t.el().textContent!.replace(/\s+/g, ' ')).toContain(
    'Unknown evidence: 4 other developers have no sufficient evidence for at least one requested competency. Unknown is not a disqualification; check them before deciding.',
  );
  expect([...t.el().querySelectorAll('li a')].map((a) => a.getAttribute('href'))).toEqual([
    '/ui-05?scoreId=9',
    '/ui-05?scoreId=10',
  ]);
  await t.check(0);
  await t.check(2);
  await t.find();
  t.ctl.verify();
  expect(t.el().querySelector('[role=alert]')).not.toBeNull();
});

it('shows no candidates and pages with the same query', async () => {
  const t = await open();
  await t.check(1);
  await t.find();
  await t.flush(
    '/api/v1/staffing-insights?competencyIds=2&minLevel=5&page=0&size=50',
    STAFF(PAGE([], 120)),
  );
  expect(t.rows(0)).toEqual([['No developer reaches this level.']]);
  t.el().querySelector('nav[aria-label="Candidate pages"]')!.querySelectorAll('button')[1].click();
  await t.flush(
    '/api/v1/staffing-insights?competencyIds=2&minLevel=5&page=1&size=50',
    STAFF(PAGE([], 120, 1)),
  );
  t.ctl.verify();
});

it('ranks evidence-backed training gaps with a grounded reason and lists unknowns apart', async () => {
  const t = await open();
  await t.team('4');
  await t.flush('/api/v1/role-gaps?teamId=4&page=0&size=1', {
    asOf: '2026-06-01',
    developers: PAGE([]),
    priorities: [
      PRIORITY({}),
      PRIORITY({
        competencyId: 2,
        competency: 'GO',
        below: 1,
        meanGap: null,
        priority: null,
        mixed: true,
      }),
    ],
    unknowns: [
      PRIORITY({ competencyId: 3, competency: 'SQL', below: 0, unknown: 3, meanGap: null }),
    ],
  });
  t.ctl.verify();
  expect([...t.el().querySelectorAll('caption')].map((c) => c.textContent!.trim())).toEqual([
    'Evidence-backed gaps, ranked by mean gap times members below target',
    'Unknown: not enough evidence, not counted as gaps',
  ]);
  expect(t.rows(0)).toEqual([
    [
      'JAVA',
      '2 of 4',
      '1.5',
      '3',
      '2 of 4 members whose role targets JAVA are below it by 1.5 on average, from published evidence.',
    ],
    [
      'GO',
      '1 of 4',
      'Not averaged: mixed methodologies or scopes',
      'Not ranked: mixed methodologies or scopes',
      '1 of 4 members whose role targets GO are below it, from published evidence.',
    ],
  ]);
  expect(t.rows(1)).toEqual([['SQL', '3 of 4']]);
  await t.team('');
  t.ctl.verify();
  expect(t.el().querySelector('table')).toBeNull();
  await t.team('4');
  await t.flush('/api/v1/role-gaps?teamId=4&page=0&size=1', {
    asOf: '2026-06-01',
    developers: PAGE([]),
    priorities: [],
    unknowns: [],
  });
  expect(t.rows(0)).toEqual([['No evidence-backed gaps.']]);
  expect(t.rows(1)).toEqual([['None.']]);
});
