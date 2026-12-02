import { provideHttpClient } from '@angular/common/http';
import {
  HttpTestingController,
  provideHttpClientTesting,
  TestRequest,
} from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from './app.routes';
import { POLL_MS } from './jobs-page';
import { SessionService } from './session';

// Stand-in for the browser EventSource: tests push named events and errors.
class FakeSource {
  static last: FakeSource;
  readonly listeners: Record<string, (e: MessageEvent) => void> = {};
  onerror: (() => void) | null = null;
  closed = false;
  constructor(readonly url: string) {
    FakeSource.last = this;
  }
  addEventListener(type: string, fn: (e: MessageEvent) => void) {
    this.listeners[type] = fn;
  }
  close() {
    this.closed = true;
  }
  emit(type: string, id: number, data = '{}') {
    this.listeners[type]({ lastEventId: String(id), data } as MessageEvent);
  }
}

const RUN = (o = {}) => ({
  id: 5,
  runType: 'BASELINE',
  scopeKey: 'org',
  executionState: 'RUNNING',
  publicationState: 'UNPUBLISHED',
  createdAt: '2026-06-01T09:00:00Z',
  ...o,
});
const STATUS = (o = {}) => ({
  runId: 5,
  paused: false,
  lastEventId: 10,
  tasks: { QUEUED: 2, RUNNING: 1 },
  ...o,
});
const RUNS = '/api/v1/assessment-runs?page=0&size=20';
const STATUS_URL = '/api/v1/runs/5/status';

async function open(runs: object[] = [RUN()], total = 1) {
  vi.stubGlobal('EventSource', FakeSource);
  TestBed.configureTestingModule({
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const me = TestBed.inject(SessionService).load();
  ctl
    .expectOne('/api/v1/auth/me')
    .flush({ username: 'u', displayName: 'U', permissions: ['CONTROL_JOBS'] });
  await me;
  const h = await RouterTestingHarness.create('/ui-10');
  const el = () => h.routeNativeElement!;
  const settle = async () => {
    await new Promise((r) => setTimeout(r));
    await h.fixture.whenStable();
    h.detectChanges();
  };
  const req = async (url: string) => {
    let r!: TestRequest;
    await vi.waitFor(() => (r = ctl.expectOne(url)));
    return r;
  };
  const q = <T extends HTMLElement>(s: string) => el().querySelector<T>(s)!;
  const norm = (s: string | null) => s!.replace(/\s+/g, ' ').trim();
  const all = (s: string) =>
    [...el().querySelectorAll(s)].map((e) =>
      e.tagName === 'TR'
        ? [...e.children].map((c) => norm(c.textContent)).join(' ')
        : norm(e.textContent),
    );
  const button = (label: string) =>
    [...el().querySelectorAll('button')].find((b) => norm(b.textContent) === label)!;
  const press = async (label: string) => {
    button(label).click();
    await settle();
  };
  const status = async (s: object = STATUS()) => {
    (await req(STATUS_URL)).flush(s);
    await settle();
  };
  (await req(RUNS)).flush({ items: runs, total, page: 0, size: 20 });
  await settle();
  const openRun = async (s: object = STATUS()) => {
    q('tbody button').click();
    await status(s);
  };
  return { h, ctl, el, q, all, button, press, req, settle, status, openRun, norm };
}

afterEach(() => {
  TestBed.inject(HttpTestingController).verify();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

it('lists runs with paging, and an empty queue', async () => {
  const t = await open([RUN()], 45);
  expect(t.all('tbody tr')).toEqual(['#5 BASELINE org RUNNING UNPUBLISHED 2026-06-01 09:00 Open']);
  expect(t.q('tbody button').getAttribute('aria-label')).toBe('Open run 5');
  expect(t.el().querySelector('section')).toBeNull();
  await t.press('Next');
  (await t.req('/api/v1/assessment-runs?page=1&size=20')).flush({
    items: [],
    total: 45,
    page: 1,
    size: 20,
  });
  await t.settle();
  expect(t.all('tbody tr')).toEqual(['No runs.']);
});

it('opens a run: status snapshot, task counts and a live stream', async () => {
  const t = await open();
  await t.openRun(STATUS({ paused: true }));
  expect(t.norm(t.q('h2').textContent)).toBe('Run #5 (paused)');
  expect(t.all('section tbody tr')).toEqual(['QUEUED 2', 'RUNNING 1']);
  expect(t.all('section [role=status]')).toEqual(['Live updates connected.']);
  // R7 #3: the stream resumes after the snapshot's cursor, so nothing between the two is lost.
  expect(FakeSource.last.url).toBe('/api/v1/events/stream?runId=5&after=10');
  expect(t.button('Reconnect live updates')).toBeUndefined();
  FakeSource.last.emit('TASK_STATUS', 11, '{"state":"RUNNING"}');
  await t.status(STATUS({ lastEventId: 11, tasks: {} }));
  expect(t.norm(t.q('h2').textContent)).toBe('Run #5');
  expect(t.all('section tbody tr')).toEqual(['No tasks.']);
  FakeSource.last.emit('RUN_CONTROL', 12, '{"paused":true}');
  await t.status(STATUS({ lastEventId: 12 }));
  // a replayed or duplicate event changes nothing and costs no request
  FakeSource.last.emit('TASK_STATUS', 12);
  FakeSource.last.emit('TASK_STATUS', 3);
  await t.settle();
  expect(t.all('ol li')).toEqual([
    '#11 TASK_STATUS {"state":"RUNNING"}',
    '#12 RUN_CONTROL {"paused":true}',
  ]);
  expect(t.q('ol').getAttribute('aria-label')).toBe('Progress events (latest last)');
});

it('keeps the 50 latest events', async () => {
  const t = await open();
  await t.openRun();
  for (let i = 11; i <= 61; i++) {
    FakeSource.last.emit('TASK_STATUS', i);
    await t.status(STATUS({ lastEventId: i }));
  }
  const items = t.all('ol li');
  expect(items).toHaveLength(50);
  expect(items[0]).toBe('#12 TASK_STATUS {}');
});

it('falls back to polling the replay from the last sequence on disconnect, then reconnects', async () => {
  const t = await open();
  await t.openRun();
  const first = FakeSource.last;
  vi.useFakeTimers();
  first.onerror!();
  await vi.advanceTimersByTimeAsync(0);
  t.h.detectChanges();
  expect(first.closed).toBe(true);
  expect(t.all('section [role=status]')).toEqual([
    'Live updates disconnected: checking every 5 seconds.',
  ]);
  await vi.advanceTimersByTimeAsync(POLL_MS);
  t.ctl.expectOne('/api/v1/events?runId=5&after=10').flush({
    events: [
      { id: 10, type: 'TASK_STATUS', state: {} },
      { id: 11, type: 'TASK_STATUS', state: { a: 1 } },
    ],
    next: 11,
  });
  await vi.advanceTimersByTimeAsync(0);
  t.ctl.expectOne(STATUS_URL).flush(STATUS({ lastEventId: 11 }));
  await vi.advanceTimersByTimeAsync(POLL_MS);
  t.ctl.expectOne('/api/v1/events?runId=5&after=11').flush({ events: [], next: 11 });
  await vi.advanceTimersByTimeAsync(POLL_MS);
  t.ctl.expectOne('/api/v1/events?runId=5&after=11').flush(null, { status: 500, statusText: 'x' });
  await vi.advanceTimersByTimeAsync(0);
  t.h.detectChanges();
  expect(t.all('ol li')).toEqual(['#11 TASK_STATUS {"a":1}']);
  expect(t.all('section [role=status]')).toEqual([
    'Live updates disconnected and the server did not answer: retrying.',
  ]);
  t.button('Reconnect live updates').click();
  await vi.advanceTimersByTimeAsync(POLL_MS);
  t.h.detectChanges();
  expect(FakeSource.last).not.toBe(first);
  expect(FakeSource.last.url).toBe('/api/v1/events/stream?runId=5&after=11');
  expect(t.button('Reconnect live updates')).toBeUndefined();
  expect(t.all('section [role=status]')).toEqual(['Live updates connected.']);
  t.h.fixture.destroy();
  expect(FakeSource.last.closed).toBe(true);
});

it('applies pause, resume and retry and reports the task count', async () => {
  const t = await open();
  await t.openRun();
  for (const a of ['pause', 'resume', 'retry']) {
    await t.press(a);
    const r = await t.req(`/api/v1/jobs/runs/5/${a}`);
    expect(r.request.method).toBe('POST');
    r.flush({ tasks: 3 });
    await t.status();
    expect(t.all('section [role=status]')[1]).toBe(`${a}: applied to 3 tasks.`);
  }
});

it('asks before cancelling', async () => {
  const t = await open();
  await t.openRun();
  await t.press('cancel');
  expect(t.norm(t.q('section [role=alert]').textContent)).toBe(
    'Cancel run #5? Its queued and running tasks stop. Yes, cancel the run Keep running',
  );
  await t.press('Keep running');
  expect(t.el().querySelector('section [role=alert]')).toBeNull();
  await t.press('cancel');
  await t.press('Yes, cancel the run');
  expect(t.el().querySelector('section [role=alert]')).toBeNull();
  (await t.req('/api/v1/jobs/runs/5/cancel')).flush({ tasks: 4 });
  await t.status();
  expect(t.all('section [role=status]')[1]).toBe('cancel: applied to 4 tasks.');
  await t.press('cancel');
  t.q('tbody button').click();
  await t.status();
  expect(t.el().querySelector('section [role=alert]')).toBeNull();
  expect(t.all('section [role=status]')).toEqual(['Live updates connected.']);
  expect(t.all('ol li')).toEqual([]);
});

it('shows a refused control inline', async () => {
  const t = await open();
  await t.openRun();
  await t.press('pause');
  (await t.req('/api/v1/jobs/runs/5/pause')).flush(
    { detail: 'Run is finished' },
    { status: 409, statusText: 'x' },
  );
  await t.settle();
  expect(t.all('[role=alert]')).toEqual(['Run is finished']);
  await t.press('retry');
  (await t.req('/api/v1/jobs/runs/5/retry')).flush(null, { status: 403, statusText: 'x' });
  await t.settle();
  expect(t.all('[role=alert]')).toEqual(['The job control failed. Try again.']);
  expect(TestBed.inject(Router).url).toBe('/ui-10');
});

it('sets the priority', async () => {
  const t = await open();
  await t.openRun();
  expect(t.q<HTMLInputElement>('#job-priority').value).toBe('0');
  const i = t.q<HTMLInputElement>('#job-priority');
  i.value = '-7';
  i.dispatchEvent(new Event('input'));
  await t.press('Set priority');
  const r = await t.req('/api/v1/jobs/runs/5/priority');
  expect(r.request.method).toBe('PUT');
  expect(r.request.body).toEqual({ value: -7 });
  r.flush({ tasks: 2 });
  await t.settle();
  expect(t.all('section [role=status]')[1]).toBe('priority -7: applied to 2 tasks.');
  await t.press('Set priority');
  (await t.req('/api/v1/jobs/runs/5/priority')).flush(null, { status: 400, statusText: 'x' });
  await t.settle();
  expect(t.all('[role=alert]')).toEqual([
    'The priority change failed. Use a whole number from -1000 to 1000.',
  ]);
  await t.press('Set priority');
  (await t.req('/api/v1/jobs/runs/5/priority')).flush(
    { detail: 'Run is finished' },
    { status: 403, statusText: 'x' },
  );
  await t.settle();
  expect(t.all('[role=alert]')).toEqual(['Run is finished']);
  expect(TestBed.inject(Router).url).toBe('/ui-10');
});

it('shows no run and opens no stream when the status cannot be read', async () => {
  const t = await open();
  await t.openRun();
  const first = FakeSource.last;
  t.q('tbody button').click();
  (await t.req(STATUS_URL)).flush(null, { status: 500, statusText: 'x' });
  await t.settle();
  expect(first.closed).toBe(true);
  expect(FakeSource.last).toBe(first);
  expect(t.el().querySelector('section')).toBeNull();
  expect(t.all('[role=alert]')).toEqual(['Could not load the data. Reload the page to try again.']);
});
