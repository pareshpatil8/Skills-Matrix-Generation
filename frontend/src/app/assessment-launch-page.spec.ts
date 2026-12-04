import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { AssessmentLaunchPage } from './assessment-launch-page';

const RUN = {
  id: 9,
  runType: 'BASELINE',
  executionState: 'RUNNING',
  publicationState: 'NOT_PUBLISHED',
};

async function setup() {
  TestBed.configureTestingModule({
    providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const nav = vi.spyOn(TestBed.inject(Router), 'navigateByUrl').mockResolvedValue(true);
  const f = TestBed.createComponent(AssessmentLaunchPage);
  const el: HTMLElement = f.nativeElement;
  const settle = async () => {
    await f.whenStable();
    f.detectChanges();
  };
  f.detectChanges();
  const q = <T extends HTMLElement>(s: string) => el.querySelector<T>(s)!;
  const set = (id: string, v: string) => {
    const i = q<HTMLInputElement>('#' + id);
    i.value = v;
    i.dispatchEvent(new Event(i.tagName === 'SELECT' ? 'change' : 'input'));
  };
  const check = (id: string) => {
    q<HTMLInputElement>('#' + id).click();
  };
  const click = async (label: string) => {
    [...el.querySelectorAll('button')].find((b) => b.textContent!.trim() === label)!.click();
    await settle();
  };
  const reply = async (method: string, url: string, body: object | null, status = 200) => {
    const r = await vi.waitFor(() => ctl.expectOne(url));
    expect(r.request.method).toBe(method);
    r.flush(body, { status, statusText: 'x' });
    await new Promise((x) => setTimeout(x));
    await settle();
    return r.request.body;
  };
  const summary = () =>
    [...el.querySelectorAll('dl')[0].querySelectorAll('dt')].map(
      (d) => `${d.textContent}=${d.nextElementSibling!.textContent}`,
    );
  const alert = () => el.querySelector('[role=alert]');
  return { f, el, ctl, nav, q, set, check, click, reply, summary, alert, settle };
}
type T = Awaited<ReturnType<typeof setup>>;

it('starts with the default summary, no messages and no run', async () => {
  const t = await setup();
  expect(t.q('h1').textContent).toBe('Assessment launch');
  expect(t.summary()).toEqual([
    'Developers=every active developer',
    'Projects=every active project',
    'Teams=all teams',
    'Excluded developers=none',
    'Excluded projects=none',
    'History window=all history',
    'Scheduled=no',
  ]);
  expect(t.el.textContent).not.toContain('Created run');
  expect(t.alert()).toBeNull();
  expect(t.el.querySelector('[role=status]')).toBeNull();
  expect(t.el.querySelector('#al-from')).toBeNull();
  expect([...t.el.querySelectorAll('button')].map((b) => b.disabled)).toEqual([
    false,
    false,
    false,
    false,
  ]);
  expect(t.el.textContent).not.toContain('Expected work');
});

it('summarizes the selectors as they are typed', async () => {
  const t = await setup();
  t.set('al-developers', '3, 1 3');
  t.set('al-projects', '8');
  t.set('al-groups', 'team-a\nteam-b, team-a');
  t.set('al-excludeDevelopers', '4');
  t.set('al-excludeProjects', '5 6');
  t.set('al-window', '12');
  t.check('al-scheduled');
  await t.settle();
  expect(t.summary()).toEqual([
    'Developers=3, 1',
    'Projects=8',
    'Teams=team-a, team-b',
    'Excluded developers=4',
    'Excluded projects=5, 6',
    'History window=last 12 months',
    'Scheduled=yes, repeats on every scheduler tick',
  ]);
  t.set('al-window', 'CUSTOM');
  await t.settle();
  expect(t.summary()[5]).toBe('History window=from (not set) onwards');
  t.set('al-from', '2025-01-01');
  await t.settle();
  expect(t.summary()[5]).toBe('History window=from 2025-01-01 onwards');
  t.set('al-to', '2025-06-30');
  await t.settle();
  expect(t.summary()[5]).toBe('History window=from 2025-01-01 to 2025-06-30');
});

it('creates a profile, then saves a new version of it', async () => {
  const t = await setup();
  t.set('al-name', 'Backend');
  t.set('al-developers', '3 1');
  t.set('al-groups', 'team-a');
  t.set('al-window', '6');
  await t.click('Create profile');
  const body = await t.reply(
    'POST',
    '/api/v1/assessment-profiles',
    { profileId: 4, versionNo: 1 },
    201,
  );
  expect(body).toEqual({
    name: 'Backend',
    selectors: {
      groups: ['team-a'],
      projects: [],
      developers: [3, 1],
      excludeProjects: [],
      excludeDevelopers: [],
      scheduled: false,
      months: 6,
    },
  });
  expect(t.q('[role=status]').textContent).toBe('Profile #4 created as version 1.');
  expect(t.q<HTMLInputElement>('#al-profileId').value).toBe('4');
  t.set('al-excludeProjects', '7');
  await t.click('Save as new version');
  const v = await t.reply('POST', '/api/v1/assessment-profiles/4/versions', { versionNo: 2 }, 201);
  expect(v.excludeProjects).toEqual([7]);
  expect(t.q('[role=status]').textContent).toBe('Profile #4 saved as version 2.');
  expect(t.alert()).toBeNull();
});

it('sends a custom range with and without an end date', async () => {
  const t = await setup();
  t.set('al-name', 'N');
  t.set('al-window', 'CUSTOM');
  await t.settle();
  t.set('al-from', '2025-01-01');
  await t.click('Create profile');
  const a = await t.reply(
    'POST',
    '/api/v1/assessment-profiles',
    { profileId: 1, versionNo: 1 },
    201,
  );
  expect(a.selectors.from).toBe('2025-01-01T00:00:00Z');
  expect('to' in a.selectors).toBe(false);
  expect('months' in a.selectors).toBe(false);
  t.set('al-to', '2025-02-01');
  await t.click('Save as new version');
  const b = await t.reply('POST', '/api/v1/assessment-profiles/1/versions', { versionNo: 2 }, 201);
  expect(b.from).toBe('2025-01-01T00:00:00Z');
  expect(b.to).toBe('2025-02-01T00:00:00Z');
});

it('requires the fields an action needs and links the errors to them', async () => {
  const t = await setup();
  await t.click('Create profile');
  expect(t.alert()!.textContent).toContain('Fix the following:');
  expect(t.alert()!.textContent).toContain('Profile name is missing or not valid.');
  expect(t.q('#al-name').getAttribute('aria-invalid')).toBe('true');
  expect(t.q('#al-profileId').getAttribute('aria-invalid')).toBe('false');
  const link = t.q<HTMLAnchorElement>('[role=alert] a');
  const click = new MouseEvent('click', { cancelable: true });
  link.dispatchEvent(click);
  expect(click.defaultPrevented).toBe(true);
  expect(document.activeElement).toBe(t.q('#al-name'));
  await t.click('Save as new version');
  expect(t.alert()!.textContent).toContain('Profile id is missing or not valid.');
  t.ctl.verify();
  t.set('al-name', 'ok');
  await t.settle();
  expect(t.alert()!.textContent).not.toContain('Profile name');
});

it('requires the start of a custom range', async () => {
  const t = await setup();
  t.set('al-window', 'CUSTOM');
  await t.settle();
  await t.click('Launch run');
  expect(t.alert()!.textContent).toContain('From date is missing or not valid.');
  expect(t.q('#al-from').getAttribute('aria-invalid')).toBe('true');
  t.ctl.verify();
});

it.each([
  ['developers', 'Developer ids'],
  ['projects', 'Project ids'],
  ['excludeDevelopers', 'Excluded developer ids'],
  ['excludeProjects', 'Excluded project ids'],
])('rejects a non numeric or non positive id in %s', async (field, label) => {
  const t = await setup();
  for (const bad of ['abc', '0', '-1', '1234567890123456']) {
    t.set('al-' + field, `5 ${bad}`);
    await t.click('Launch run');
    expect(t.q('#al-' + field).getAttribute('aria-invalid')).toBe('true');
    expect(t.alert()!.textContent).toContain(`${label} is missing or not valid.`);
  }
  t.set('al-' + field, '5, 123456789012345');
  await t.click('Launch run');
  t.ctl.expectOne('/api/v1/assessment-runs');
});

it('rejects a malformed or over long profile id and name', async () => {
  const t = await setup();
  for (const bad of ['x', '0', '1234567890123456']) {
    t.set('al-name', 'n');
    t.set('al-profileId', bad);
    await t.click('Save as new version');
    expect(t.alert()!.textContent).toContain('Profile id');
  }
  t.set('al-profileId', '');
  t.set('al-name', 'x'.repeat(201));
  await t.click('Create profile');
  expect(t.alert()!.textContent).toContain('Profile name');
  expect(t.q('#al-name').getAttribute('maxlength')).toBe('200');
  t.ctl.verify();
});

async function launched(t: T, runType: string, id: number) {
  await t.click('Launch run');
  const body = await t.reply('POST', '/api/v1/assessment-runs', { runId: id }, 201);
  await t.reply('GET', `/api/v1/assessment-runs/${id}`, { ...RUN, id, runType });
  return body;
}

it('launches an ad hoc baseline run and shows its status with a link to the results', async () => {
  const t = await setup();
  t.set('al-projects', '2');
  const body = await launched(t, 'BASELINE', 9);
  expect(body).toEqual({
    runType: 'BASELINE',
    selectors: {
      groups: [],
      projects: [2],
      developers: [],
      excludeProjects: [],
      excludeDevelopers: [],
      scheduled: false,
    },
  });
  expect(t.q('[role=status]').textContent).toBe('Run #9 created.');
  expect(t.el.querySelectorAll('h2')[4].textContent).toBe('Created run');
  const dl = t.el.querySelectorAll('dl')[1];
  expect(
    [...dl.querySelectorAll('dt')].map(
      (d) => `${d.textContent}=${d.nextElementSibling!.textContent}`,
    ),
  ).toEqual([
    'Run=#9 BASELINE',
    'Execution=RUNNING',
    'Publication=NOT_PUBLISHED: Incomplete: not published',
  ]);
  const a = t.q<HTMLAnchorElement>('a[href="/ui-02"]');
  expect(a.textContent).toBe('Open the results in the management overview');
});

it('launches a targeted run of a saved profile without ad hoc selectors', async () => {
  const t = await setup();
  t.set('al-profileId', '57');
  t.set('al-runType', 'TARGETED_DELTA');
  t.set('al-projects', '2');
  const body = await launched(t, 'TARGETED_DELTA', 10);
  expect(body).toEqual({ runType: 'TARGETED_DELTA', profileId: 57 });
  expect(t.q('[role=status]').textContent).toBe('Run #10 created.');
});

it('shows the reason for a 400 or 409 inline and clears it on the next success', async () => {
  const t = await setup();
  t.set('al-name', 'n');
  await t.click('Create profile');
  await t.reply(
    'POST',
    '/api/v1/assessment-profiles',
    { detail: 'a custom range needs from before to' },
    400,
  );
  expect(t.alert()!.textContent).toBe('a custom range needs from before to');
  expect(t.el.querySelector('[role=status]')).toBeNull();
  t.set('al-profileId', '3');
  await t.click('Save as new version');
  await t.reply(
    'POST',
    '/api/v1/assessment-profiles/3/versions',
    { detail: 'Unknown profile' },
    409,
  );
  expect(t.alert()!.textContent).toBe('Unknown profile');
  await t.click('Save as new version');
  await t.reply('POST', '/api/v1/assessment-profiles/3/versions', { versionNo: 2 }, 201);
  expect(t.alert()).toBeNull();
});

it('shows a generic message for other failures and goes to access-denied on 403', async () => {
  const t = await setup();
  await t.click('Launch run');
  await t.reply('POST', '/api/v1/assessment-runs', null, 500);
  expect(t.alert()!.textContent).toBe(
    'The request was not accepted. Check the values and your permissions, then try again.',
  );
  await t.click('Launch run');
  await t.reply('POST', '/api/v1/assessment-runs', { detail: 'secret' }, 403);
  expect(t.nav).toHaveBeenCalledExactlyOnceWith('/access-denied');
  expect(t.alert()).toBeNull();
});

it('keeps the idempotency key across a failed launch and takes a new one after a success', async () => {
  const t = await setup();
  const key = async (status: number, body: object | null) => {
    await t.click('Launch run');
    const r = await vi.waitFor(() => t.ctl.expectOne('/api/v1/assessment-runs'));
    const k = r.request.headers.get('Idempotency-Key');
    r.flush(body, { status, statusText: 'x' });
    await new Promise((x) => setTimeout(x));
    await t.settle();
    return k;
  };
  const first = await key(500, null);
  expect(first).toMatch(/^[0-9a-f-]{36}$/);
  expect(await key(201, { runId: 9 })).toBe(first);
  await t.reply('GET', '/api/v1/assessment-runs/9', { ...RUN, id: 9 });
  const next = await key(500, null);
  expect(next).toMatch(/^[0-9a-f-]{36}$/);
  expect(next).not.toBe(first);
});

it('disables the actions while a request is running', async () => {
  const t = await setup();
  await t.click('Launch run');
  expect([...t.el.querySelectorAll('button')].map((b) => b.disabled)).toEqual([
    true,
    true,
    true,
    true,
  ]);
  expect(t.q('[role=status]').textContent).toBe('Loading…');
  await t.reply('POST', '/api/v1/assessment-runs', null, 500);
  expect([...t.el.querySelectorAll('button')].map((b) => b.disabled)).toEqual([
    false,
    false,
    false,
    false,
  ]);
});

const EST = {
  projects: 3,
  developers: null,
  sourceVersions: 40,
  aiParts: 12,
  reused: 5,
  toAnalyse: 7,
};
const lines = (t: T) =>
  [...t.el.querySelectorAll('h2')[4].nextElementSibling!.querySelectorAll('li')].map((l) =>
    l.textContent!.replace(/\s+/g, ' ').trim(),
  );

it('estimates the expected work of the scope before launch and drops it when the scope changes', async () => {
  const t = await setup();
  t.set('al-projects', '2');
  await t.click('Estimate work');
  const body = await t.reply('POST', '/api/v1/assessment-runs/estimate', EST);
  expect(body).toEqual({
    selectors: {
      groups: [],
      projects: [2],
      developers: [],
      excludeProjects: [],
      excludeDevelopers: [],
      scheduled: false,
    },
  });
  expect(t.el.querySelectorAll('h2')[4].textContent).toBe('Expected work');
  expect(lines(t)).toEqual([
    'Projects in scope: 3',
    'Developers: every contributor in scope (fixed after attribution)',
    'Source versions already collected in the window: 40',
    'Parts for AI analysis: 12; covered by earlier analysis: 5; still to analyse: 7',
  ]);
  expect(t.el.textContent).toContain('so the work can be larger');
  expect(t.alert()).toBeNull();
  expect(t.el.querySelector('[role=status]')).toBeNull();
  t.set('al-projects', '3');
  await t.settle();
  expect(t.el.textContent).not.toContain('Expected work');
});

it('estimates a saved profile with its named developers, and reports a refusal', async () => {
  const t = await setup();
  t.set('al-profileId', '57');
  await t.click('Estimate work');
  expect(
    await t.reply('POST', '/api/v1/assessment-runs/estimate', { ...EST, developers: 4 }),
  ).toEqual({
    profileId: 57,
  });
  expect(lines(t)[1]).toBe('Developers: 4');
  await t.click('Estimate work');
  await t.reply(
    'POST',
    '/api/v1/assessment-runs/estimate',
    { detail: 'The scope has no ACTIVE project' },
    400,
  );
  expect(t.alert()!.textContent).toBe('The scope has no ACTIVE project');
});

it('is routed at UI-09 for RUN_ASSESSMENT only', async () => {
  const { routes } = await import('./app.routes');
  const r = routes.find((x) => x.path === 'ui-09')!;
  expect(r.component).toBe(AssessmentLaunchPage);
  expect(r.canActivate).toHaveLength(1);
  expect(routes.filter((x) => x.component === AssessmentLaunchPage)).toHaveLength(1);
});
