import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { SessionService } from './session';
import { TaxonomyPage } from './taxonomy-page';

const V = '/api/v1/taxonomy/versions';
const CAND = '/api/v1/taxonomy/candidates?status=PROPOSED';
const VERSIONS = [
  {
    id: 1,
    name: 'Base',
    status: 'ACTIVE',
    experimental: false,
    approvedBy: 'a',
    activatedAt: '2025-01-02T03:04:00Z',
  },
  { id: 2, name: 'Next', status: 'DRAFT', experimental: true, approvedBy: null, activatedAt: null },
  {
    id: 3,
    name: 'Old',
    status: 'RETIRED',
    experimental: false,
    approvedBy: 'a',
    activatedAt: '2024-01-02T03:04:00Z',
  },
];
const CANDIDATES = [
  {
    id: 11,
    technologyCode: 'GO',
    code: 'GO_CORE',
    name: 'Go core',
    rationale: 'seen often',
    evidenceCount: 12,
  },
  {
    id: 12,
    technologyCode: 'RS',
    code: 'RS_CORE',
    name: 'Rust core',
    rationale: null,
    evidenceCount: 3,
  },
];
const model = () => ({
  technologies: [{ code: 'JAVA', name: 'Java' }],
  competencies: [{ technologyCode: 'JAVA', code: 'JAVA_CORE', name: 'Core' }],
  indicators: [{ competencyCode: 'JAVA_CORE', code: 'IND1', name: 'Indicator', description: null }],
  roleTargets: [{ roleCode: 'DEV', competencyCode: 'JAVA_CORE', targetLevel: 5 }],
});
const tree = (i: number) => ({ version: VERSIONS[i], model: model() });
const APPROVER = ['MANAGE_TAXONOMY', 'APPROVE_METHODOLOGY'];

async function setup(
  perms = APPROVER,
  versions: unknown[] = VERSIONS,
  cands: unknown[] = CANDIDATES,
) {
  TestBed.configureTestingModule({
    providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const nav = vi.spyOn(TestBed.inject(Router), 'navigateByUrl').mockResolvedValue(true);
  const me = TestBed.inject(SessionService).load();
  ctl.expectOne('/api/v1/auth/me').flush({ username: 'u', displayName: 'U', permissions: perms });
  await me;
  const f = TestBed.createComponent(TaxonomyPage);
  const el: HTMLElement = f.nativeElement;
  const settle = async () => {
    await new Promise((x) => setTimeout(x));
    await f.whenStable();
    f.detectChanges();
  };
  f.detectChanges();
  const q = <T extends HTMLElement>(s: string) => el.querySelector<T>(s)!;
  const reply = async (url: string, body: object | null, status = 200) => {
    const r = await vi.waitFor(() => ctl.expectOne((x) => x.urlWithParams === url));
    r.flush(body, { status, statusText: 'x' });
    await settle();
    return r.request;
  };
  const reload = async (
    versionsBody: object | null = VERSIONS,
    candBody: object | null = CANDIDATES,
  ) => {
    await reply(V, versionsBody);
    await reply(CAND, candBody);
  };
  await reload(versions, cands);
  const set = (id: string, v: string) => {
    const i = q<HTMLInputElement>('#' + id);
    i.value = v;
    i.dispatchEvent(new Event(i.tagName === 'SELECT' ? 'change' : 'input'));
  };
  const btn = (label: string) =>
    [...el.querySelectorAll('button')].find(
      (b) => b.textContent!.trim() === label || b.getAttribute('aria-label') === label,
    )!;
  const click = async (label: string) => {
    btn(label).click();
    await settle();
  };
  const submit = async (form: string) => {
    q(form).dispatchEvent(new Event('submit'));
    await settle();
  };
  const alert = () => el.querySelector('[role=alert]');
  const text = () => el.textContent!.replace(/\s+/g, ' ');
  return { f, el, ctl, nav, q, reply, reload, set, btn, click, submit, alert, settle, text };
}
type T = Awaited<ReturnType<typeof setup>>;

async function view(t: T, i: number, name: string) {
  await t.click(`View ${name}`);
  await t.reply(`${V}/${VERSIONS[i].id}`, tree(i));
}

it('lists versions and proposed candidates', async () => {
  const t = await setup();
  expect(t.q('h1').textContent).toBe('Skills and role target administration');
  const rows = [...t.el.querySelectorAll('table')[0].querySelectorAll('tbody tr')].map((r) => [
    ...[...r.querySelectorAll('th,td')].slice(0, 4).map((c) => c.textContent!.trim()),
    ...[...r.querySelectorAll('button')].map((b) => b.getAttribute('aria-label')),
  ]);
  expect(rows).toEqual([
    ['#1', 'Base', 'ACTIVE', '2025-01-02 03:04', 'View Base', 'Export Base'],
    ['#2', 'Next', 'DRAFT (experimental)', 'never', 'View Next', 'Export Next', 'Activate Next'],
    ['#3', 'Old', 'RETIRED', '2024-01-02 03:04', 'View Old', 'Export Old'],
  ]);
  const cands = [...t.el.querySelectorAll('table')[1].querySelectorAll('tbody tr')].map((r) => [
    ...[...r.querySelectorAll('td')].slice(0, 5).map((c) => c.textContent!.trim()),
    ...[...r.querySelectorAll('button')].map((b) => b.getAttribute('aria-label')),
  ]);
  expect(cands).toEqual([
    ['GO', 'GO_CORE', 'Go core', 'seen often', '12', 'Approve Go core', 'Reject Go core'],
    ['RS', 'RS_CORE', 'Rust core', 'none', '3', 'Approve Rust core', 'Reject Rust core'],
  ]);
  expect(t.el.querySelectorAll('table')[0].querySelector('caption')!.textContent!.trim()).toBe(
    'Taxonomy versions',
  );
  expect(t.el.querySelector('[role=status]')).toBeNull();
  expect(t.alert()).toBeNull();
  expect(t.el.querySelector('[role=alertdialog]')).toBeNull();
  expect(t.el.querySelector('app-taxonomy-editor')).toBeNull();
});

it('shows empty states', async () => {
  const t = await setup(APPROVER, [], []);
  const [a, b] = [...t.el.querySelectorAll('table')];
  expect(a.querySelector('tbody td')!.textContent).toBe('No taxonomy versions.');
  expect(a.querySelector('tbody td')!.getAttribute('colspan')).toBe('5');
  expect(b.querySelector('tbody td')!.textContent).toBe('No proposed candidates.');
  expect(b.querySelector('tbody td')!.getAttribute('colspan')).toBe('6');
});

it('hides activation and candidate decisions without APPROVE_METHODOLOGY', async () => {
  const t = await setup(['MANAGE_TAXONOMY'], VERSIONS, CANDIDATES);
  expect([...t.el.querySelectorAll('button')].map((b) => b.getAttribute('aria-label'))).toEqual(
    expect.not.arrayContaining(['Activate Next']),
  );
  expect(t.text()).not.toContain('Approve');
  expect(t.text()).not.toContain('Reject');
  expect(t.el.querySelector('#cand-draft')).toBeNull();
  expect(t.el.querySelectorAll('table')[1].querySelectorAll('th')).toHaveLength(5);
});

it('uses the narrow candidate table width without APPROVE_METHODOLOGY', async () => {
  const empty = await setup(['MANAGE_TAXONOMY'], [], []);
  expect(
    empty.el.querySelectorAll('table')[1].querySelector('tbody td')!.getAttribute('colspan'),
  ).toBe('5');
});

it('shows an error when the lists cannot be loaded and goes to access-denied on 403', async () => {
  TestBed.configureTestingModule({
    providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const nav = vi.spyOn(TestBed.inject(Router), 'navigateByUrl').mockResolvedValue(true);
  const f = TestBed.createComponent(TaxonomyPage);
  f.detectChanges();
  expect(f.nativeElement.querySelector('[role=status]').textContent).toBe('Loading…');
  ctl.expectOne(V).flush(null, { status: 500, statusText: 'x' });
  await new Promise((x) => setTimeout(x));
  f.detectChanges();
  expect(f.nativeElement.querySelector('[role=alert]').textContent).toBe(
    'Could not load the data. Reload the page to try again.',
  );
  expect(nav).not.toHaveBeenCalled();
  const empty = f.nativeElement.querySelectorAll('tbody td');
  expect(empty[0].textContent).toBe('No taxonomy versions.');
  const g = TestBed.createComponent(TaxonomyPage);
  g.detectChanges();
  ctl.expectOne(V).flush(null, { status: 403, statusText: 'x' });
  await new Promise((x) => setTimeout(x));
  expect(nav).toHaveBeenCalledExactlyOnceWith('/access-denied');
  const h = TestBed.createComponent(TaxonomyPage);
  h.detectChanges();
  ctl.expectOne(V).flush(VERSIONS);
  await new Promise((x) => setTimeout(x));
  ctl.expectOne(CAND).flush(null, { status: 500, statusText: 'x' });
  await new Promise((x) => setTimeout(x));
  h.detectChanges();
  expect(h.nativeElement.querySelectorAll('table')[1].querySelector('tbody td').textContent).toBe(
    'No proposed candidates.',
  );
});

it('shows an ACTIVE or RETIRED version read-only', async () => {
  const t = await setup();
  await view(t, 0, 'Base');
  expect([...t.el.querySelectorAll('h2')].map((h) => h.textContent)).toContain(
    'Version #1: Base (ACTIVE)',
  );
  expect(t.text()).toContain(
    'This version is ACTIVE and read-only. Clone the active version to make a draft.',
  );
  expect(t.el.querySelectorAll('app-taxonomy-editor')).toHaveLength(4);
  expect(t.el.querySelectorAll('app-taxonomy-editor form')).toHaveLength(0);
  const body = [...t.el.querySelectorAll('app-taxonomy-editor')].map((e) =>
    [...e.querySelectorAll('tbody td')].map((c) => c.textContent),
  );
  expect(body).toEqual([
    ['JAVA', 'Java'],
    ['JAVA', 'JAVA_CORE', 'Core'],
    ['JAVA_CORE', 'IND1', 'Indicator', ''],
    ['DEV', 'JAVA_CORE', '5'],
  ]);
  const heads = [...t.el.querySelectorAll('app-taxonomy-editor')].map((e) =>
    [...e.querySelectorAll('th')].map((h) => h.textContent),
  );
  expect(heads).toEqual([
    ['Code', 'Name'],
    ['Technology code', 'Code', 'Name'],
    ['Competency code', 'Code', 'Name', 'Description'],
    ['Role code', 'Competency code', 'Target level (0 to 10)'],
  ]);
  await t.click('View Old');
  await t.reply(`${V}/3`, tree(2));
  expect(t.text()).toContain('This version is RETIRED and read-only.');
});

it('shows a failed view as an error', async () => {
  const t = await setup();
  await t.click('View Base');
  await t.reply(`${V}/1`, null, 500);
  expect(t.alert()!.textContent).toBe('Could not load the data. Reload the page to try again.');
});

it('activates a draft only after confirmation and refreshes everything', async () => {
  const t = await setup();
  await view(t, 1, 'Next');
  await t.click('Activate Next');
  expect(t.q('[role=alertdialog]').textContent).toContain('Activate version #2 (Next)?');
  expect(t.q('[role=alertdialog]').textContent).toContain('replaces the current ACTIVE version');
  await t.click('Cancel');
  expect(t.el.querySelector('[role=alertdialog]')).toBeNull();
  t.ctl.expectNone(`${V}/2/activate`);
  await t.click('Activate Next');
  await t.click('Confirm activation');
  expect(t.el.querySelector('[role=alertdialog]')).toBeNull();
  expect((await t.reply(`${V}/2/activate`, null, 204)).method).toBe('POST');
  await t.reply(V, VERSIONS);
  await t.reply(`${V}/2`, { ...tree(1), version: { ...VERSIONS[1], status: 'ACTIVE' } });
  await t.reply(CAND, CANDIDATES);
  expect(t.q('[role=status]').textContent).toBe('Version #2 is now ACTIVE.');
  expect(t.text()).toContain('This version is ACTIVE and read-only.');
});

it('shows why an activation was refused', async () => {
  const t = await setup();
  await t.click('Activate Next');
  await t.click('Confirm activation');
  await t.reply(
    `${V}/2/activate`,
    { detail: 'A taxonomy without indicators cannot be activated' },
    409,
  );
  expect(t.alert()!.textContent).toBe('A taxonomy without indicators cannot be activated');
  expect(t.el.querySelector('[role=status]')).toBeNull();
  await t.click('Activate Next');
  await t.click('Confirm activation');
  await t.reply(`${V}/2/activate`, null, 500);
  expect(t.alert()!.textContent).toContain('you cannot activate a draft you created');
});

it('clones the active version into a named draft', async () => {
  const t = await setup();
  await t.submit('form[aria-labelledby=clone-title]');
  expect(t.q('#clone-error').textContent).toBe('A name of 1 to 100 characters is required.');
  expect(t.q('#clone-name').getAttribute('aria-invalid')).toBe('true');
  expect(t.q('#clone-name').getAttribute('maxlength')).toBe('100');
  t.set('clone-name', 'x'.repeat(101));
  await t.submit('form[aria-labelledby=clone-title]');
  expect(t.q('#clone-error')).not.toBeNull();
  t.set('clone-name', 'Q3');
  await t.submit('form[aria-labelledby=clone-title]');
  expect(t.el.querySelector('#clone-error')).toBeNull();
  const r = await t.reply(`${V}/clone`, null, 201);
  expect(r.method).toBe('POST');
  expect(r.body).toEqual({ name: 'Q3' });
  await t.reload();
  expect(t.q('[role=status]').textContent).toBe('Draft "Q3" created from the active version.');
  expect(t.q<HTMLInputElement>('#clone-name').value).toBe('');
});

it('shows why a clone was refused', async () => {
  const t = await setup();
  t.set('clone-name', 'Q3');
  await t.submit('form[aria-labelledby=clone-title]');
  await t.reply(`${V}/clone`, { detail: 'No ACTIVE taxonomy to clone' }, 409);
  expect(t.alert()!.textContent).toBe('No ACTIVE taxonomy to clone');
  expect(t.q<HTMLInputElement>('#clone-name').value).toBe('Q3');
  await t.submit('form[aria-labelledby=clone-title]');
  await t.reply(`${V}/clone`, null, 500);
  expect(t.alert()!.textContent).toBe(
    'The clone was not accepted. Check the name and that an active version exists.',
  );
});

const pick = (t: T, file: File | null) =>
  Object.defineProperty(t.q('#import-file'), 'files', {
    value: { item: () => file },
    configurable: true,
  });
const IMPORT = 'form[aria-labelledby=import-title]';

it('requires a name and a workbook for an import', async () => {
  const t = await setup();
  pick(t, null);
  await t.submit(IMPORT);
  expect(t.q('#import-error').textContent).toContain('an .xlsx file are required');
  pick(t, new File(['x'], 'tax.xlsx'));
  await t.submit(IMPORT);
  expect(t.q('#import-error')).not.toBeNull();
  t.set('import-name', 'Imported');
  pick(t, null);
  await t.submit(IMPORT);
  expect(t.q('#import-error')).not.toBeNull();
  t.ctl.verify();
});

it('imports a workbook as a draft', async () => {
  const t = await setup();
  const file = new File(['x'], 'tax.xlsx');
  t.set('import-name', 'Imported');
  pick(t, file);
  await t.submit(IMPORT);
  const r = await t.reply(`${V}/import`, null, 201);
  expect(r.method).toBe('POST');
  expect((r.body as FormData).get('name')).toBe('Imported');
  expect((r.body as FormData).get('file')).toBe(file);
  await t.reload();
  expect(t.q('[role=status]').textContent).toBe('Draft "Imported" imported.');
  expect(t.q<HTMLInputElement>('#import-name').value).toBe('');
  expect(t.el.querySelector('#import-error')).toBeNull();
  expect(t.q('#import-file').getAttribute('accept')).toBe('.xlsx');
});

it('lists the rejected rows of an import and leaves nothing imported', async () => {
  const t = await setup();
  t.set('import-name', 'Imported');
  pick(t, new File(['x'], 'tax.xlsx'));
  await t.submit(IMPORT);
  await t.reply(
    `${V}/import`,
    {
      detail: 'Import rejected, nothing was changed',
      errors: [
        { sheet: 'Technologies', row: 3, column: 'code', kind: 'BLANK' },
        { sheet: 'Indicators', row: 9, column: 'name', kind: 'TOO_LONG' },
      ],
    },
    422,
  );
  expect(t.alert()!.textContent).toBe('Import rejected, nothing was changed');
  const rows = [...t.el.querySelectorAll('table')[0].querySelectorAll('tbody tr')].map((r) =>
    [...r.querySelectorAll('td')].map((c) => c.textContent),
  );
  expect(t.el.querySelectorAll('table')[0].querySelector('caption')!.textContent!.trim()).toBe(
    'Rejected rows (nothing was imported)',
  );
  expect(rows).toEqual([
    ['Technologies', '3', 'code', 'BLANK'],
    ['Indicators', '9', 'name', 'TOO_LONG'],
  ]);
  expect(t.q<HTMLInputElement>('#import-name').value).toBe('Imported');
  t.ctl.expectNone(V);
  // the next attempt clears the rows
  await t.submit(IMPORT);
  expect(t.el.querySelectorAll('table')).toHaveLength(2);
  await t.reply(`${V}/import`, { detail: 'bad file' }, 400);
  expect(t.alert()!.textContent).toBe('bad file');
  expect(t.el.querySelectorAll('table')).toHaveLength(2);
  await t.submit(IMPORT);
  await t.reply(`${V}/import`, null, 500);
  expect(t.alert()!.textContent).toBe('The import was not accepted. Check the name and the file.');
  expect(t.nav).not.toHaveBeenCalled();
  await t.submit(IMPORT);
  await t.reply(`${V}/import`, null, 403);
  expect(t.nav).toHaveBeenCalledExactlyOnceWith('/access-denied');
});

it('exports a version as a download', async () => {
  const t = await setup();
  URL.createObjectURL = vi.fn(() => 'blob:x');
  URL.revokeObjectURL = vi.fn();
  let name = '';
  const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (
    this: HTMLAnchorElement,
  ) {
    name = `${this.download}|${this.href}`;
  });
  await t.click('Export Next');
  const r = await t.reply(`${V}/2/export`, new Blob(['x']));
  expect(r.responseType).toBe('blob');
  expect(name).toBe('taxonomy-2.xlsx|blob:x');
  expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:x');
  click.mockRestore();
  await t.click('Export Base');
  await t.reply(`${V}/1/export`, null, 500);
  expect(t.alert()!.textContent).toBe('The export failed. Try again.');
});

it('approves a candidate into a chosen draft and rejects another', async () => {
  const t = await setup();
  const approve = t.btn('Approve Go core') as HTMLButtonElement;
  expect(approve.disabled).toBe(true);
  expect([...t.el.querySelectorAll('#cand-draft option')].map((o) => o.textContent)).toEqual([
    'Select a draft version',
    '#2 Next',
  ]);
  expect(t.q('label[for=cand-draft]').textContent).toBe('Add approved candidates to draft version');
  t.set('cand-draft', '2');
  await t.settle();
  expect(approve.disabled).toBe(false);
  await t.click('Approve Go core');
  const r = await t.reply('/api/v1/taxonomy/candidates/11/approve', null, 204);
  expect(r.method).toBe('POST');
  expect(r.body).toEqual({ draftVersionId: 2 });
  await t.reload();
  expect(t.q('[role=status]').textContent).toBe('Candidate Go core approved into draft #2.');
  await t.click('Reject Rust core');
  const rej = await t.reply('/api/v1/taxonomy/candidates/12/reject', null, 204);
  expect(rej.method).toBe('POST');
  expect(rej.body).toBeNull();
  await t.reload();
  expect(t.q('[role=status]').textContent).toBe('Candidate Rust core rejected.');
});

it('shows why a candidate decision was refused', async () => {
  const t = await setup();
  t.set('cand-draft', '2');
  await t.settle();
  await t.click('Approve Go core');
  await t.reply(
    '/api/v1/taxonomy/candidates/11/approve',
    { detail: 'Only a DRAFT taxonomy can be changed' },
    409,
  );
  expect(t.alert()!.textContent).toBe('Only a DRAFT taxonomy can be changed');
  await t.click('Approve Go core');
  await t.reply('/api/v1/taxonomy/candidates/11/approve', null, 500);
  expect(t.alert()!.textContent).toContain('you did not propose it yourself');
  await t.click('Reject Go core');
  await t.reply('/api/v1/taxonomy/candidates/11/reject', null, 500);
  expect(t.alert()!.textContent).toBe('The candidate could not be rejected.');
});

const CASES = [
  {
    title: 'Technologies',
    id: 'tech',
    coll: 'technologies',
    add: { code: 'GO', name: 'Go' },
    row: 'technologies JAVA',
    item: 'technologies/JAVA',
    edit: { name: 'Java 21' },
    editBody: { name: 'Java 21' },
    first: 'JAVA',
    values: ['JAVA', 'Java'],
    upsert: false,
  },
  {
    title: 'Competencies',
    id: 'comp',
    coll: 'competencies',
    add: { technologyCode: 'GO', code: 'GO_CORE', name: 'Core' },
    row: 'competencies JAVA JAVA_CORE',
    item: 'competencies/JAVA_CORE',
    edit: { name: 'Core skills' },
    editBody: { name: 'Core skills' },
    first: 'JAVA',
    values: ['JAVA', 'JAVA_CORE', 'Core'],
    upsert: false,
  },
  {
    title: 'Indicators',
    id: 'ind',
    coll: 'indicators',
    add: { competencyCode: 'JAVA_CORE', code: 'IND2', name: 'Two', description: 'Why' },
    row: 'indicators JAVA_CORE IND1',
    item: 'indicators/JAVA_CORE/IND1',
    edit: { name: 'One', description: 'Because' },
    editBody: { name: 'One', description: 'Because' },
    first: 'JAVA_CORE',
    values: ['JAVA_CORE', 'IND1', 'Indicator', ''],
    upsert: false,
  },
  {
    title: 'Role targets',
    id: 'target',
    coll: 'role-targets',
    add: { roleCode: 'DEV', competencyCode: 'JAVA_CORE', targetLevel: '7' },
    row: 'role targets DEV JAVA_CORE',
    item: 'role-targets/DEV/JAVA_CORE',
    edit: { targetLevel: '9' },
    editBody: { roleCode: 'DEV', competencyCode: 'JAVA_CORE', targetLevel: 9 },
    first: 'DEV',
    values: ['DEV', 'JAVA_CORE', '5'],
    upsert: true,
  },
];
const ED = '/api/v1/taxonomy/versions/2/';
const form = (c: (typeof CASES)[number]) => `form[aria-label$="${c.title}"]`.replace('$=', '$=');

describe.each(CASES)('$title editor on a DRAFT version', (c) => {
  const fill = (t: T, v: object) =>
    Object.entries(v).forEach(([k, x]) => t.set(`${c.id}-${k}`, String(x)));
  const open = async () => {
    const t = await setup();
    await view(t, 1, 'Next');
    return t;
  };

  it('adds a row and reloads the version', async () => {
    const t = await open();
    expect(t.q(form(c)).getAttribute('aria-label')).toBe(`Add ${c.title}`);
    expect(t.q(form(c) + ' h4').textContent).toBe(`Add ${c.title.toLowerCase()}`);
    fill(t, c.add);
    await t.submit(form(c));
    const r = await t.reply(ED + c.coll, null, 201);
    expect(r.method).toBe(c.upsert ? 'PUT' : 'POST');
    expect(r.body).toEqual({ ...c.add, ...(c.upsert ? { targetLevel: 7 } : {}) });
    await t.reply(`${V}/2`, tree(1));
    expect(t.alert()).toBeNull();
    expect(t.q<HTMLInputElement>(`#${c.id}-${Object.keys(c.add)[0]}`).value).toBe('');
  });

  it('flags invalid fields, links to them and sends nothing', async () => {
    const t = await open();
    await t.submit(form(c));
    expect(t.alert()!.textContent).toContain('Fix the following:');
    expect(t.alert()!.textContent).toContain(
      'Code is missing or not valid.'.replace(
        'Code',
        c.id === 'target'
          ? 'Role code'
          : c.id === 'comp'
            ? 'Technology code'
            : c.id === 'ind'
              ? 'Competency code'
              : 'Code',
      ),
    );
    const first = Object.keys(c.add)[0];
    expect(t.q(`#${c.id}-${first}`).getAttribute('aria-invalid')).toBe('true');
    const ev = new MouseEvent('click', { cancelable: true });
    t.q('[role=alert] a').dispatchEvent(ev);
    expect(ev.defaultPrevented).toBe(true);
    expect(document.activeElement).toBe(t.q(`#${c.id}-${first}`));
    t.ctl.verify();
  });

  it('edits a row with its key fields read-only, then returns to adding', async () => {
    const t = await open();
    await t.click(`Edit ${c.row}`);
    expect(t.q(form(c)).getAttribute('aria-label')).toBe(`Edit ${c.title}`);
    expect(t.q(form(c) + ' h4').textContent).toBe(`Edit ${c.title.toLowerCase()}`);
    expect(t.q<HTMLInputElement>(`#${c.id}-${Object.keys(c.add)[0]}`).value).toBe(c.first);
    expect(t.q<HTMLInputElement>(`#${c.id}-${Object.keys(c.add)[0]}`).disabled).toBe(true);
    expect(Object.keys(c.add).map((k) => t.q<HTMLInputElement>(`#${c.id}-${k}`).value)).toEqual(
      c.values,
    );
    fill(t, c.edit);
    await t.submit(form(c));
    const r = await t.reply(ED + (c.upsert ? c.coll : c.item), null, 204);
    expect(r.method).toBe('PUT');
    expect(r.body).toEqual(c.editBody);
    await t.reply(`${V}/2`, tree(1));
    expect(t.q(form(c)).getAttribute('aria-label')).toBe(`Add ${c.title}`);
    expect(t.q<HTMLInputElement>(`#${c.id}-${Object.keys(c.add)[0]}`).disabled).toBe(false);
  });

  it('cancels an edit', async () => {
    const t = await open();
    await t.click(`Edit ${c.row}`);
    const f = t.q(form(c));
    [...f.querySelectorAll('button')].find((b) => b.textContent === 'Cancel')!.click();
    await t.settle();
    expect(t.q(form(c)).getAttribute('aria-label')).toBe(`Add ${c.title}`);
    expect(t.q<HTMLInputElement>(`#${c.id}-${Object.keys(c.add)[0]}`).disabled).toBe(false);
    expect(t.q<HTMLInputElement>(`#${c.id}-${Object.keys(c.add)[0]}`).value).toBe('');
    expect([...t.q(form(c)).querySelectorAll('button')].map((b) => b.textContent)).toEqual([
      'Save',
    ]);
  });

  it('deletes a row and reloads the version', async () => {
    const t = await open();
    await t.click(`Delete ${c.row}`);
    const r = await t.reply(ED + c.item, null, 204);
    expect(r.method).toBe('DELETE');
    expect(r.body).toBeNull();
    await t.reply(`${V}/2`, tree(1));
  });

  it('shows why a change was refused', async () => {
    const t = await open();
    await t.click(`Delete ${c.row}`);
    await t.reply(ED + c.item, { detail: 'Only a DRAFT taxonomy can be changed' }, 409);
    expect(t.alert()!.textContent).toBe('Only a DRAFT taxonomy can be changed');
    await t.click(`Delete ${c.row}`);
    await t.reply(ED + c.item, null, 500);
    expect(t.alert()!.textContent).toBe(
      'The row could not be deleted. Check that the version is a draft, then try again.',
    );
    fill(t, c.add);
    await t.submit(form(c));
    await t.reply(ED + c.coll, { detail: 'Unknown technology' }, 400);
    expect(t.alert()!.textContent).toBe('Unknown technology');
    await t.submit(form(c));
    await t.reply(ED + c.coll, null, 500);
    expect(t.alert()!.textContent).toBe(
      'The change was not accepted. Check the values and that the version is a draft, then try again.',
    );
  });
});

it('shows an empty table for a draft without rows', async () => {
  const t = await setup();
  await t.click('View Next');
  await t.reply(`${V}/2`, {
    version: VERSIONS[1],
    model: { technologies: [], competencies: [], indicators: [], roleTargets: [] },
  });
  const empties = [...t.el.querySelectorAll('app-taxonomy-editor tbody td')].map((d) => [
    d.textContent,
    d.getAttribute('colspan'),
  ]);
  expect(empties).toEqual([
    ['None.', '3'],
    ['None.', '4'],
    ['None.', '5'],
    ['None.', '4'],
  ]);
});

it('validates codes, names, descriptions and levels', async () => {
  const t = await setup();
  await view(t, 1, 'Next');
  const bad = async (id: string, v: string) => {
    t.set('target-roleCode', 'DEV');
    t.set('target-competencyCode', 'C');
    t.set('target-targetLevel', '3');
    t.set('ind-competencyCode', 'C');
    t.set('ind-code', 'I');
    t.set('ind-name', 'n');
    t.set(id, v);
    await t.submit('form[aria-label="Add Indicators"]');
    await t.submit('form[aria-label="Add Role targets"]');
  };
  const invalid = (id: string) => t.q('#' + id).getAttribute('aria-invalid');
  for (const v of ['', 'lower', '_X', 'A B', 'A'.repeat(65)]) {
    await bad('ind-code', v);
    expect(invalid('ind-code')).toBe('true');
  }
  for (const v of ['A', '0', 'A_1', 'A'.repeat(64)]) {
    await bad('ind-code', v);
    expect(invalid('ind-code')).toBe('false');
  }
  await bad('ind-name', 'x'.repeat(201));
  expect(invalid('ind-name')).toBe('true');
  await bad('ind-name', 'x'.repeat(200));
  expect(invalid('ind-name')).toBe('false');
  await bad('ind-description', 'x'.repeat(1001));
  expect(invalid('ind-description')).toBe('true');
  await bad('ind-description', 'x'.repeat(1000));
  expect(invalid('ind-description')).toBe('false');
  await bad('ind-name', '');
  expect(invalid('ind-name')).toBe('true');
  for (const v of ['', '-1', '11', '1.5']) {
    await bad('target-targetLevel', v);
    expect(invalid('target-targetLevel')).toBe('true');
  }
  for (const v of ['0', '10', '7']) {
    await bad('target-targetLevel', v);
    expect(invalid('target-targetLevel')).toBe('false');
  }
  expect(t.q('#target-targetLevel').getAttribute('type')).toBe('number');
  expect(t.q('#tech-code').getAttribute('type')).toBe('text');
});

it('is routed at UI-12 for MANAGE_TAXONOMY only', async () => {
  const { routes } = await import('./app.routes');
  const r = routes.find((x) => x.path === 'ui-12')!;
  expect(r.component).toBe(TaxonomyPage);
  expect(r.canActivate).toHaveLength(1);
  expect(routes.filter((x) => x.component === TaxonomyPage)).toHaveLength(1);
});

describe('four-eyes refusals', () => {
  const REASON = 'The creator of a taxonomy version cannot activate it';

  it('shows the reason of a 403 inline for an approver on activate, approve and reject', async () => {
    const t = await setup();
    await t.click('Activate Next');
    await t.click('Confirm activation');
    await t.reply(`${V}/2/activate`, { detail: REASON }, 403);
    expect(t.alert()!.textContent).toBe(REASON);
    t.set('cand-draft', '2');
    await t.settle();
    await t.click('Approve Go core');
    await t.reply('/api/v1/taxonomy/candidates/11/approve', { detail: 'You proposed it' }, 403);
    expect(t.alert()!.textContent).toBe('You proposed it');
    await t.click('Reject Go core');
    await t.reply('/api/v1/taxonomy/candidates/11/reject', { detail: 'No self decision' }, 403);
    expect(t.alert()!.textContent).toBe('No self decision');
    await t.click('Reject Go core');
    await t.reply('/api/v1/taxonomy/candidates/11/reject', null, 403);
    expect(t.alert()!.textContent).toBe('The candidate could not be rejected.');
    expect(t.nav).not.toHaveBeenCalled();
  });

  it('still goes to access-denied on a 403 without APPROVE_METHODOLOGY', async () => {
    const t = await setup(['MANAGE_TAXONOMY']);
    const page = t.f.componentInstance as unknown as {
      activate(v: unknown): Promise<void>;
      reject(c: unknown): Promise<void>;
    };
    void page.activate(VERSIONS[1]);
    await t.reply(`${V}/2/activate`, { detail: REASON }, 403);
    expect(t.nav).toHaveBeenCalledExactlyOnceWith('/access-denied');
    expect(t.el.querySelector('[role=alert]')).toBeNull();
    void page.reject(CANDIDATES[0]);
    await t.reply('/api/v1/taxonomy/candidates/11/reject', { detail: REASON }, 403);
    expect(t.nav).toHaveBeenCalledTimes(2);
  });
});
