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
import { SessionService } from './session';

const BASE = '/api/v1/reports/exports';
const FAIL = { status: 500, statusText: 'x' };
const JOB = (o = {}, r = {}) => ({
  id: 7,
  format: 'XLSX',
  status: 'QUEUED',
  error: null,
  request: {
    fields: ['DEVELOPER', 'ECI'],
    mask: true,
    snapshotIds: [],
    teamId: null,
    developerId: null,
    ...r,
  },
  createdAt: '2026-06-01T10:05:00Z',
  expiresAt: null,
  ...o,
});
const ALL = [
  'DEVELOPER',
  'USERNAME',
  'COMPETENCY',
  'EVIDENCE_STATE',
  'PROFICIENCY',
  'ECI',
  'AS_OF',
  'STATUS',
  'METHODOLOGY',
  'SCOPE',
];

async function open(
  jobs: object[] = [],
  snapshots: object[] = [{ id: 3, runId: 9, finalizedAt: '2026-05-31T23:00:00Z' }],
) {
  TestBed.configureTestingModule({
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const me = TestBed.inject(SessionService).load();
  ctl
    .expectOne('/api/v1/auth/me')
    .flush({ username: 'u', displayName: 'U', permissions: ['EXPORT_REPORTS'] });
  await me;
  const h = await RouterTestingHarness.create('/ui-15');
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
  const text = (s: string) => norm(q(s).textContent);
  const texts = (s: string) => [...el().querySelectorAll(s)].map((e) => norm(e.textContent));
  const rows = () =>
    [...el().querySelectorAll('tbody tr')].map((r) =>
      [...r.children].map((c) => norm(c.textContent)),
    );
  const click = async (s: string | HTMLElement) => {
    (typeof s === 'string' ? q(s) : s).click();
    await settle();
  };
  const change = async (s: string, value?: string) => {
    const i = q<HTMLInputElement>(s);
    if (value !== undefined) i.value = value;
    i.dispatchEvent(new Event(i.tagName === 'INPUT' && i.type === 'number' ? 'input' : 'change'));
    await settle();
  };
  (await req('/api/v1/snapshots')).flush({ items: snapshots, total: 1, page: 0, size: 50 });
  (await req('/api/v1/teams')).flush([{ id: 4, name: 'Core' }]);
  (await req(BASE)).flush(jobs);
  await settle();
  return { ctl, el, q, text, texts, rows, click, change, req, settle, norm };
}

afterEach(() => TestBed.inject(HttpTestingController).verify());

it('lists the history with scope, fields, masking, status and an empty state', async () => {
  const t = await open([
    JOB(
      { id: 9, status: 'FAILED', error: 'More than 2 results' },
      { snapshotIds: [3, 4], teamId: 4, developerId: 8, mask: false },
    ),
    JOB(),
  ]);
  expect(t.rows()).toEqual([
    [
      '#9',
      '2026-06-01 10:05',
      'XLSX',
      'Snapshots 3, 4, team #4, developer #8',
      'DEVELOPER, ECI',
      'No',
      'FAILED: More than 2 results',
      '',
    ],
    ['#7', '2026-06-01 10:05', 'XLSX', 'Current profile', 'DEVELOPER, ECI', 'Yes', 'QUEUED', ''],
  ]);
  expect(t.text('caption')).toBe('Your exports (newest first) Refresh');
  expect(t.text('aside[role=note]')).toContain('incomplete coverage, not low proficiency');
  expect(t.el().querySelector('[role=status]')).toBeNull();
  expect(t.text('label[for=ex-s3]')).toBe('Snapshot #3 (run #9, finalized 2026-05-31 23:00 UTC)');
  expect([...t.el().querySelectorAll('#ex-team option')].map((o) => o.textContent)).toEqual([
    'All teams',
    'Core',
  ]);
  expect(t.text('fieldset')).toContain('Raw code and evidence text are never exported.');
  expect(t.q<HTMLInputElement>('#ex-mask').checked).toBe(true);
  expect(t.q<HTMLInputElement>('#ex-XLSX').checked).toBe(true);
  expect(t.q<HTMLInputElement>('#ex-PDF').checked).toBe(false);
  expect(t.text('label[for=ex-PDF]')).toBe('PDF');
  expect(t.text('label[for=ex-XLSX]')).toBe('Excel (XLSX)');
  expect(t.texts('fieldset:first-of-type label')).toEqual([
    'Developer name',
    'Username',
    'Competency',
    'Evidence state',
    'Proficiency',
    'ECI',
    'As of',
    'Publication status',
    'Methodology',
    'Assessment scope',
  ]);
});

it('shows empty states for snapshots and history', async () => {
  const t = await open([], []);
  expect(t.rows()).toEqual([['No exports yet.']]);
  expect(t.text('fieldset:nth-of-type(3)')).toContain('No finalized snapshots.');
});

it('requests the default export: all fields, masked, XLSX, current profile', async () => {
  const t = await open();
  expect(t.q<HTMLButtonElement>('button[type=submit]').disabled).toBe(false);
  t.q('form').dispatchEvent(new Event('submit'));
  const r = await t.req(BASE);
  expect(r.request.method).toBe('POST');
  expect(r.request.body).toEqual({
    format: 'XLSX',
    fields: ALL,
    mask: true,
    snapshotIds: [],
    teamId: null,
    developerId: null,
  });
  r.flush({ jobId: 12 });
  (await t.req(BASE)).flush([JOB({ id: 12 })]);
  await t.settle();
  expect(t.text('[role=status]')).toBe(
    'Export #12 queued. Refresh the list to see when it is ready.',
  );
  expect(t.rows()[0][0]).toBe('#12');
  t.q('form').dispatchEvent(new Event('submit'));
  (await t.req(BASE)).flush(null, FAIL);
  await t.settle();
  expect(t.el().querySelector('[role=status]')).toBeNull();
});

it('sends the chosen fields in display order, format, scope and masking', async () => {
  const t = await open();
  for (const f of ALL.filter((f) => !['ECI', 'DEVELOPER'].includes(f))) await t.change('#ex-' + f);
  await t.change('#ex-ECI');
  await t.change('#ex-ECI');
  await t.click('#ex-mask');
  await t.click('#ex-PDF');
  await t.click('#ex-XLSX');
  await t.click('#ex-PDF');
  await t.change('#ex-s3');
  await t.change('#ex-team', '4');
  await t.change('#ex-dev', '8');
  expect(t.q<HTMLInputElement>('#ex-PDF').checked).toBe(true);
  t.q('form').dispatchEvent(new Event('submit'));
  const r = await t.req(BASE);
  expect(r.request.body).toEqual({
    format: 'PDF',
    fields: ['DEVELOPER', 'ECI'],
    mask: false,
    snapshotIds: [3],
    teamId: 4,
    developerId: 8,
  });
  r.flush({ jobId: 13 });
  (await t.req(BASE)).flush([]);
  await t.settle();
});

it('needs at least one field and shows a failed request', async () => {
  const t = await open();
  for (const f of ALL) await t.change('#ex-' + f);
  expect(t.q<HTMLButtonElement>('button[type=submit]').disabled).toBe(true);
  await t.change('#ex-s3');
  await t.change('#ex-s3');
  await t.change('#ex-COMPETENCY');
  t.q('form').dispatchEvent(new Event('submit'));
  const r = await t.req(BASE);
  expect(r.request.body).toMatchObject({ fields: ['COMPETENCY'], snapshotIds: [] });
  r.flush(null, FAIL);
  await t.settle();
  expect(t.text('[role=alert]')).toBe('The export request failed. Try again.');
});

it('refreshes the history', async () => {
  const t = await open();
  await t.click('caption button');
  (await t.req(BASE)).flush([JOB({ status: 'READY', expiresAt: '2026-06-01T11:05:00Z' })]);
  await t.settle();
  expect(t.rows()[0].slice(6)).toEqual(['READY', 'Download (once, until 11:05 UTC)']);
});

it('downloads a ready file once, then reloads; a failed download says why', async () => {
  const t = await open([
    JOB({ status: 'READY', format: 'PDF', expiresAt: '2026-06-01T11:05:00Z' }),
  ]);
  URL.createObjectURL = vi.fn(() => 'blob:x');
  URL.revokeObjectURL = vi.fn();
  let name = '';
  const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (
    this: HTMLAnchorElement,
  ) {
    name = `${this.download}|${this.href}`;
  });
  const button = t.q<HTMLButtonElement>('tbody button');
  expect(button.getAttribute('aria-label')).toBe('Download export 7');
  button.click();
  const r = await t.req(`${BASE}/7/file`);
  expect(r.request.responseType).toBe('blob');
  r.flush(new Blob(['x']));
  (await t.req(BASE)).flush([JOB({ status: 'DOWNLOADED' })]);
  await t.settle();
  expect(name).toBe('smg-export-7.pdf|blob:x');
  expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:x');
  expect(t.rows()[0][6]).toBe('DOWNLOADED');
  expect(t.el().querySelector('tbody button')).toBeNull();
  click.mockRestore();
});

it('explains a failed download', async () => {
  const t = await open([JOB({ status: 'READY', expiresAt: '2026-06-01T11:05:00Z' })]);
  await t.click('tbody button');
  (await t.req(`${BASE}/7/file`)).flush(new Blob(['x']), { status: 404, statusText: 'x' });
  await t.settle();
  expect(t.text('[role=alert]')).toBe(
    'The download failed: the file may have expired or been downloaded already. Request a new export.',
  );
});
