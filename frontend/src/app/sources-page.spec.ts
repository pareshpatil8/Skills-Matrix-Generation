import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { SessionService } from './session';
import { SourcesPage } from './sources-page';

const SRC = (o = {}) => ({
  id: 1,
  kind: 'GITLAB',
  name: 'GL',
  baseUrl: 'https://gl.example',
  credentialAliasId: 7,
  credentialAlias: 'gl-token',
  enabled: true,
  plaintextHttp: false,
  projectInclude: [],
  projectExclude: [],
  ...o,
});
const CRED = (o = {}) => ({
  id: 7,
  alias: 'gl-token',
  keyId: 'k1',
  createdAt: 'c1',
  rotatedAt: null,
  ...o,
});
const FAIL = { status: 500, statusText: 'x' };

async function setup(
  perms = ['MANAGE_SOURCES'],
  sources: unknown[] = [SRC()],
  creds: unknown[] = [CRED()],
) {
  TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
  const ctl = TestBed.inject(HttpTestingController);
  TestBed.inject(SessionService).load();
  ctl.expectOne('/api/v1/auth/me').flush({ username: 'u', displayName: 'U', permissions: perms });
  await new Promise((r) => setTimeout(r));
  const f = TestBed.createComponent(SourcesPage);
  const el: HTMLElement = f.nativeElement;
  const settle = async () => {
    await f.whenStable();
    f.detectChanges();
  };
  f.detectChanges();
  ctl.expectOne('/api/v1/sources').flush(sources);
  await new Promise((r) => setTimeout(r));
  if (perms.includes('MANAGE_SOURCES')) {
    ctl.expectOne('/api/v1/credentials').flush(creds);
    await new Promise((r) => setTimeout(r));
  }
  await settle();
  const q = <T extends HTMLElement>(s: string) => el.querySelector<T>(s)!;
  const type = (id: string, v: string) => {
    const i = q<HTMLInputElement>('#' + id);
    i.value = v;
    i.dispatchEvent(new Event('input'));
  };
  const click = async (label: string) => {
    [...el.querySelectorAll('button')]
      .find((b) => b.textContent!.trim() === label || b.getAttribute('aria-label') === label)!
      .click();
    await settle();
  };
  const submit = async (n: number) => {
    el.querySelectorAll('form')[n].dispatchEvent(new Event('submit'));
    await settle();
  };
  return { f, el, ctl, q, type, click, submit, settle };
}
type T = Awaited<ReturnType<typeof setup>>;
const flushReload = async (t: T, sources: unknown[] = [SRC()]) => {
  await vi.waitFor(() => t.ctl.expectOne('/api/v1/sources').flush(sources));
  await vi.waitFor(() => t.ctl.expectOne('/api/v1/credentials').flush([CRED()]));
  await t.settle();
};

it('lists sources with an HTTP badge and a not-tested marker', async () => {
  const t = await setup(
    ['MANAGE_SOURCES'],
    [
      SRC(),
      SRC({
        id: 2,
        name: 'SQ',
        baseUrl: 'http://sq',
        plaintextHttp: true,
        enabled: false,
        credentialAlias: null,
        credentialAliasId: null,
      }),
    ],
  );
  const rows = t.el.querySelectorAll('tbody tr');
  expect(t.q('table caption').textContent?.trim()).toBe('Source endpoints');
  expect(rows[0].textContent).toContain('GL');
  expect(rows[0].textContent).toContain('Yes');
  expect(rows[0].textContent).toContain('gl-token');
  expect(rows[0].textContent).toContain('Not tested');
  expect(rows[0].querySelector('.warn')).toBeNull();
  expect(rows[1].querySelector('.warn')!.textContent).toBe('HTTP: not encrypted');
  expect(rows[1].textContent).toContain('No');
  expect(rows[1].textContent).toContain('none');
  expect(t.el.querySelectorAll('thead')[0].querySelectorAll('th')).toHaveLength(8);
  expect(t.el.querySelector('[role=alert]')).toBeNull();
  expect(t.el.querySelector('[role=status]')).toBeNull();
  expect(t.q<HTMLButtonElement>('button[type=submit]').disabled).toBe(false);
});

it('starts with empty tables until data arrives and survives a credentials load failure', async () => {
  TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
  const ctl = TestBed.inject(HttpTestingController);
  TestBed.inject(SessionService).load();
  ctl
    .expectOne('/api/v1/auth/me')
    .flush({ username: 'u', displayName: 'U', permissions: ['MANAGE_SOURCES'] });
  await new Promise((r) => setTimeout(r));
  const f = TestBed.createComponent(SourcesPage);
  f.detectChanges();
  expect(f.nativeElement.querySelector('tbody td').textContent).toBe('No source endpoints.');
  ctl.expectOne('/api/v1/sources').flush([SRC()]);
  await new Promise((r) => setTimeout(r));
  ctl.expectOne('/api/v1/credentials').flush(null, FAIL);
  await vi.waitFor(() => {
    f.detectChanges();
    expect(f.nativeElement.querySelector('[role=alert]').textContent).toContain('Could not load');
  });
  expect(f.nativeElement.querySelectorAll('tbody')[1].textContent).toContain(
    'No credential aliases.',
  );
  expect(f.nativeElement.querySelectorAll('tbody')[0].textContent).toContain('GL');
});

it('shows empty tables', async () => {
  const t = await setup(['MANAGE_SOURCES'], [], []);
  const tds = [...t.el.querySelectorAll('td')];
  expect(tds.map((x) => x.textContent)).toEqual(['No source endpoints.', 'No credential aliases.']);
  expect(tds[0].getAttribute('colspan')).toBe('8');
});

it('is read-only for viewers: no forms, actions or credential request', async () => {
  const t = await setup(['VIEW_ASSESSMENTS']);
  expect(t.el.querySelector('form')).toBeNull();
  expect(t.el.querySelector('button')).toBeNull();
  expect(t.el.querySelectorAll('thead th')).toHaveLength(7);
  expect(t.el.textContent).toContain('GL');
  t.ctl.verify();
});

it('empty read-only table spans six columns', async () => {
  const t = await setup(['VIEW_ASSESSMENTS'], []);
  expect(t.q('td').getAttribute('colspan')).toBe('7');
});

it('reports a load failure', async () => {
  TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
  const ctl = TestBed.inject(HttpTestingController);
  const f = TestBed.createComponent(SourcesPage);
  f.detectChanges();
  ctl.expectOne('/api/v1/sources').flush(null, FAIL);
  await f.whenStable();
  f.detectChanges();
  expect(f.nativeElement.querySelector('[role=alert]').textContent).toContain('Could not load');
});

it('creates a source with https by default and validates first', async () => {
  const t = await setup();
  expect(t.q<HTMLInputElement>('#src-baseUrl').value).toBe('https://');
  expect(t.el.querySelector('#src-secret')).toBeNull();
  await t.submit(0);
  const err = t.q('#source-errors');
  expect(err.textContent).toContain('Name is missing or not valid.');
  expect(err.textContent).toContain('URL is missing or not valid.');
  expect(err.querySelector('a')!.getAttribute('href')).toBe('#src-name');
  expect(t.q('#src-name').getAttribute('aria-invalid')).toBe('true');
  expect(t.q('#src-kind').getAttribute('aria-invalid')).toBeNull();
  t.ctl.expectNone('/api/v1/sources');
  t.type('src-name', 'New');
  for (const bad of ['ftp://x', 'xhttp://a', 'https://a b']) {
    t.type('src-baseUrl', bad);
    await t.submit(0);
    expect(t.q('#source-errors').textContent).toContain('URL');
  }
  t.type('src-baseUrl', 'http://plain.example');
  await t.submit(0);
  expect(t.q<HTMLButtonElement>('button[type=submit]').disabled).toBe(true);
  const r = t.ctl.expectOne('/api/v1/sources');
  expect(r.request.method).toBe('POST');
  expect(r.request.body).toEqual({
    kind: 'GITLAB',
    name: 'New',
    baseUrl: 'http://plain.example',
    credentialAliasId: null,
    enabled: true,
  });
  r.flush(null, { status: 201, statusText: 'Created' });
  await flushReload(t);
  expect(t.q('[role=status]').textContent).toBe('Source saved.');
  expect(t.q<HTMLInputElement>('#src-baseUrl').value).toBe('https://');
});

it('edits without a secret while the URL is unchanged, kind locked', async () => {
  const t = await setup();
  await t.click('Edit GL');
  expect(t.q('#source-form-title').textContent?.trim()).toBe('Edit source endpoint');
  expect(t.q<HTMLSelectElement>('#src-kind').disabled).toBe(true);
  expect(t.el.querySelector('#src-secret')).toBeNull();
  t.type('src-name', 'GL2');
  await t.submit(0);
  const r = t.ctl.expectOne('/api/v1/sources/1');
  expect(r.request.method).toBe('PUT');
  expect(r.request.body).toEqual({
    name: 'GL2',
    baseUrl: 'https://gl.example',
    credentialAliasId: 7,
    enabled: true,
  });
  r.flush(null, { status: 204, statusText: 'x' });
  await flushReload(t);
  expect(t.q<HTMLSelectElement>('#src-kind').disabled).toBe(false);
  expect(t.q('#source-form-title').textContent?.trim()).toBe('New source endpoint');
});

it('forces a write-only secret when the URL changes and sends it in the same request', async () => {
  const t = await setup();
  await t.click('Edit GL');
  t.type('src-baseUrl', 'https://new.example');
  await t.settle();
  const secret = t.q<HTMLInputElement>('#src-secret');
  expect(secret.type).toBe('password');
  expect(secret.value).toBe('');
  expect(secret.autocomplete).toBe('new-password');
  await t.submit(0);
  expect(t.q('#source-errors').textContent).toContain('Secret is missing or not valid.');
  expect(secret.getAttribute('aria-invalid')).toBe('true');
  t.ctl.expectNone('/api/v1/sources/1');
  t.type('src-secret', 's3cret');
  await t.submit(0);
  t.ctl.expectNone('/api/v1/credentials/7/secret');
  const put = t.ctl.expectOne('/api/v1/sources/1');
  expect(put.request.body).toEqual({
    name: 'GL',
    baseUrl: 'https://new.example',
    credentialAliasId: 7,
    enabled: true,
    secret: 's3cret',
  });
  put.flush(null, { status: 204, statusText: 'x' });
  await flushReload(t);
  expect(t.el.querySelector('#src-secret')).toBeNull();
});

it('requires the secret when the alias changes, and for a new source with an alias', async () => {
  const t = await setup(
    ['MANAGE_SOURCES'],
    [SRC({ credentialAliasId: null, credentialAlias: null })],
  );
  await t.click('Edit GL');
  expect(t.el.querySelector('#src-secret')).toBeNull();
  t.q<HTMLSelectElement>('#src-alias').value = '1: 7';
  t.q('#src-alias').dispatchEvent(new Event('change'));
  await t.settle();
  t.type('src-secret', 'x');
  await t.submit(0);
  const put = t.ctl.expectOne('/api/v1/sources/1');
  expect(put.request.body).toEqual({
    name: 'GL',
    baseUrl: 'https://gl.example',
    credentialAliasId: 7,
    enabled: true,
    secret: 'x',
  });
  put.flush(null, { status: 204, statusText: 'x' });
  await flushReload(t);
  t.type('src-name', 'N');
  t.type('src-baseUrl', 'https://n.example');
  t.q<HTMLSelectElement>('#src-alias').value = '1: 7';
  t.q('#src-alias').dispatchEvent(new Event('change'));
  await t.settle();
  await t.submit(0);
  expect(t.q('#source-errors').textContent).toContain('Secret');
  t.type('src-secret', 'y');
  await t.submit(0);
  const post = t.ctl.expectOne('/api/v1/sources');
  expect(post.request.body).toMatchObject({ kind: 'GITLAB', credentialAliasId: 7, secret: 'y' });
  post.flush(null, { status: 201, statusText: 'x' });
  await flushReload(t);
});

it('sends no secret when the alias and URL are unchanged or no alias is bound', async () => {
  const t = await setup(
    ['MANAGE_SOURCES'],
    [SRC({ credentialAliasId: null, credentialAlias: null })],
  );
  await t.click('Edit GL');
  t.type('src-baseUrl', 'https://new.example');
  await t.settle();
  expect(t.el.querySelector('#src-secret')).toBeNull();
  await t.submit(0);
  const put = t.ctl.expectOne('/api/v1/sources/1');
  expect(put.request.body).toEqual({
    name: 'GL',
    baseUrl: 'https://new.example',
    credentialAliasId: null,
    enabled: true,
  });
  put.flush(null, { status: 204, statusText: 'x' });
  await flushReload(t);
});

it('switching between editing a source and rotating a secret clears the other form', async () => {
  const t = await setup();
  await t.click('Rotate secret for gl-token');
  await t.click('Edit GL');
  expect(t.q('#cred-form-title').textContent?.trim()).toBe('New credential alias');
  expect(t.q<HTMLInputElement>('#cred-alias').disabled).toBe(false);
  await t.click('Rotate secret for gl-token');
  expect(t.q('#source-form-title').textContent?.trim()).toBe('New source endpoint');
  expect(t.q<HTMLInputElement>('#cred-credSecret').value).toBe('');
});

it('clears an earlier failure when the next save starts', async () => {
  const t = await setup();
  await t.click('Edit GL');
  await t.submit(0);
  t.ctl.expectOne('/api/v1/sources/1').flush(null, FAIL);
  await vi.waitFor(async () => {
    await t.settle();
    expect(t.el.querySelector('[role=alert]')).not.toBeNull();
  });
  await t.submit(0);
  expect(t.el.querySelector('[role=alert]')).toBeNull();
  t.ctl.expectOne('/api/v1/sources/1').flush(null, { status: 204, statusText: 'x' });
  await flushReload(t);
});

it('lets the alias be changed from the select and cancels edits', async () => {
  const t = await setup();
  await t.click('Edit GL');
  expect(t.el.querySelectorAll('#src-alias option')).toHaveLength(2);
  await t.click('Cancel');
  expect(t.q('#source-form-title').textContent?.trim()).toBe('New source endpoint');
  expect([...t.el.querySelectorAll('button')].some((b) => b.textContent === 'Cancel')).toBe(false);
});

it('shows a failure message and keeps the form when the server rejects a save', async () => {
  const t = await setup();
  await t.click('Edit GL');
  await t.submit(0);
  t.ctl.expectOne('/api/v1/sources/1').flush(null, FAIL);
  await vi.waitFor(async () => {
    await t.settle();
    expect(t.q('[role=alert]').textContent).toContain('The server rejected the request');
  });
  expect(t.q<HTMLButtonElement>('button[type=submit]').disabled).toBe(false);
  expect(t.q('#source-form-title').textContent?.trim()).toBe('Edit source endpoint');
  expect(t.el.querySelector('[role=status]')).toBeNull();
});

it('tests a connection and shows success or error category', async () => {
  const t = await setup(
    ['MANAGE_SOURCES'],
    [SRC(), SRC({ id: 2, name: 'SQ' }), SRC({ id: 3, name: 'X' })],
  );
  await t.click('Test connection for GL');
  const r = t.ctl.expectOne('/api/v1/sources/1/test');
  expect(r.request.method).toBe('POST');
  r.flush({
    ok: true,
    version: '17.0',
    edition: 'ENTERPRISE',
    capabilities: ['a', 'b'],
    error: null,
  });
  await t.settle();
  const rows = t.el.querySelectorAll('tbody tr');
  expect(rows[0].textContent).toContain('OK: version 17.0, edition ENTERPRISE, capabilities: a, b');
  await t.click('Test connection for SQ');
  t.ctl.expectOne('/api/v1/sources/2/test').flush({
    ok: false,
    version: null,
    edition: null,
    capabilities: null,
    error: 'MISSING_SCOPE',
    detail: 'missing scope: read_api',
  });
  await t.settle();
  expect(t.el.querySelectorAll('tbody tr')[1].textContent).toContain('Failed: MISSING_SCOPE');
  expect(t.el.querySelectorAll('tbody tr')[1].textContent).toContain('missing scope: read_api');
  expect(t.el.querySelectorAll('tbody tr')[0].textContent).toContain('version 17.0');
  await t.click('Test connection for X');
  t.ctl.expectOne('/api/v1/sources/3/test').flush({
    ok: true,
    version: '1',
    edition: null,
    capabilities: [],
    error: null,
    detail: 'GitLab is newer than the last tested major 19',
  });
  await t.settle();
  expect(t.el.querySelectorAll('tbody tr')[2].textContent).toMatch(
    /edition n\/a, capabilities:\s*none/,
  );
  expect(t.el.querySelectorAll('tbody tr')[2].textContent).toContain(
    'Warning: GitLab is newer than the last tested major 19',
  );
});

it('handles a test with null capabilities and a transport failure', async () => {
  const t = await setup();
  await t.click('Test connection for GL');
  t.ctl
    .expectOne('/api/v1/sources/1/test')
    .flush({ ok: true, version: '1', edition: null, capabilities: null, error: null });
  await t.settle();
  expect(t.el.querySelector('tbody tr')!.textContent).toMatch(/capabilities:\s*none/);
  await t.click('Test connection for GL');
  t.ctl.expectOne('/api/v1/sources/1/test').flush(null, FAIL);
  await t.settle();
  expect(t.q('[role=alert]').textContent).toBe('Connection test for GL could not be run.');
  await t.click('Test connection for GL');
  expect(t.el.querySelector('[role=alert]')).toBeNull();
  t.ctl
    .expectOne('/api/v1/sources/1/test')
    .flush({ ok: false, version: null, edition: null, capabilities: null, error: 'AUTH' });
});

it('lists credentials without secrets and creates an alias', async () => {
  const t = await setup(
    ['MANAGE_SOURCES'],
    [SRC()],
    [CRED(), CRED({ id: 8, alias: 'b', rotatedAt: 'r1' })],
  );
  const rows = t.el.querySelectorAll('table')[1].querySelectorAll('tbody tr');
  expect(rows[0].textContent).toContain('k1');
  expect(rows[0].textContent).toContain('never');
  expect(rows[1].textContent).toContain('r1');
  expect(t.q('#cred-form-title').textContent?.trim()).toBe('New credential alias');
  expect(t.q<HTMLInputElement>('#cred-credSecret').type).toBe('password');
  await t.submit(1);
  expect(t.el.querySelectorAll('form')[1].textContent).toContain('Alias is missing or not valid.');
  expect(t.el.querySelectorAll('form')[1].textContent).toContain('Secret is missing or not valid.');
  expect(t.el.querySelectorAll('form')[1].querySelector('a')!.getAttribute('href')).toBe(
    '#cred-alias',
  );
  t.type('cred-alias', 'bad alias!');
  t.type('cred-credSecret', 'pw');
  await t.submit(1);
  expect(t.el.querySelectorAll('form')[1].textContent).toContain('Alias is missing');
  t.type('cred-alias', 'good.alias-1_');
  await t.submit(1);
  const r = t.ctl.expectOne('/api/v1/credentials');
  expect(r.request.method).toBe('POST');
  expect(r.request.body).toEqual({ alias: 'good.alias-1_', secret: 'pw' });
  r.flush(null, { status: 201, statusText: 'x' });
  await flushReload(t);
  expect(t.q('[role=status]').textContent).toBe('Alias created.');
  expect(t.q<HTMLInputElement>('#cred-credSecret').value).toBe('');
  expect(t.q<HTMLInputElement>('#cred-alias').value).toBe('');
});

it('rotates a secret with the alias locked, and can cancel', async () => {
  const t = await setup(['MANAGE_SOURCES'], [SRC()], [CRED(), CRED({ id: 8, alias: 'b' })]);
  await t.click('Rotate secret for b');
  expect(t.q('#cred-form-title').textContent?.trim()).toBe('Rotate secret');
  expect(t.q<HTMLInputElement>('#cred-alias').disabled).toBe(true);
  expect(t.q<HTMLInputElement>('#cred-alias').value).toBe('b');
  await t.click('Cancel');
  expect(t.q<HTMLInputElement>('#cred-alias').disabled).toBe(false);
  expect(t.q('#cred-form-title').textContent?.trim()).toBe('New credential alias');
  await t.click('Rotate secret for b');
  t.type('cred-credSecret', 'new');
  await t.submit(1);
  const r = t.ctl.expectOne('/api/v1/credentials/8/secret');
  expect(r.request.method).toBe('PUT');
  expect(r.request.body).toEqual({ secret: 'new' });
  r.flush(null, { status: 204, statusText: 'x' });
  await flushReload(t);
  expect(t.q('[role=status]').textContent).toBe('Secret rotated.');
});

it('is routed at UI-11 for managers and viewers', async () => {
  const { routes } = await import('./app.routes');
  const r = routes.find((x) => x.path === 'ui-11')!;
  expect(r.component).toBe(SourcesPage);
  expect(r.canActivate).toHaveLength(1);
  expect(routes.filter((x) => x.component === SourcesPage)).toHaveLength(1);
});

it('shows the scope summary and hides the scope editor from viewers', async () => {
  const t = await setup(
    ['VIEW_ASSESSMENTS'],
    [
      SRC({ projectInclude: ['a', 'b/c'], projectExclude: ['a/x'] }),
      SRC({ id: 2, name: 'SQ', kind: 'SONARQUBE' }),
      SRC({ id: 3, name: 'All' }),
    ],
  );
  const cells = [...t.el.querySelectorAll('tbody tr')].map((r) =>
    r.textContent!.replace(/\s+/g, ' '),
  );
  expect(cells[0]).toContain('Include: a, b/c. Exclude: a/x.');
  expect(cells[1]).toContain('Not applicable');
  expect(cells[2]).toContain('Include: all visible projects. Exclude: none.');
  expect(t.el.querySelector('form')).toBeNull();
  expect(t.el.textContent).not.toContain('Edit scope');
});

it('offers the scope editor for GitLab sources only, with the matching rules explained', async () => {
  const t = await setup(
    ['MANAGE_SOURCES'],
    [SRC({ projectInclude: ['a'] }), SRC({ id: 2, name: 'SQ', kind: 'SONARQUBE' })],
  );
  expect(
    [...t.el.querySelectorAll('button')].filter((b) => b.textContent!.trim() === 'Edit scope'),
  ).toHaveLength(1);
  expect(t.el.querySelector('#scope-help')).toBeNull();
  await t.click('Edit project scope for GL');
  expect(t.q('#scope-form-title').textContent).toContain('GL');
  expect(t.q('#scope-help').textContent).toContain('Exclusion wins over inclusion');
  expect(t.q('label[for=scope-include]').textContent).toBe('Include list');
  expect(t.q<HTMLTextAreaElement>('#scope-include').getAttribute('aria-describedby')).toBe(
    'scope-help',
  );
  expect(t.q<HTMLTextAreaElement>('#scope-include').value).toBe('a');
  expect(t.q<HTMLTextAreaElement>('#scope-exclude').value).toBe('');
  await t.click('Cancel');
  expect(t.el.querySelector('#scope-help')).toBeNull();
});

it('rejects invalid scope paths and too long lists without calling the server', async () => {
  const t = await setup();
  await t.click('Edit project scope for GL');
  t.type('scope-include', 'good\nbad path');
  t.type('scope-exclude', 'a'.repeat(95) + ',' + 'b'.repeat(95));
  await t.submit(1);
  t.ctl.expectNone('/api/v1/sources/1/scope');
  const links = [...t.el.querySelectorAll('[role=alert] a')].map((a) => a.textContent);
  expect(links).toEqual([
    'Include list is missing or not valid.',
    'Exclude list is missing or not valid.',
  ]);
  expect(t.q('#scope-include').getAttribute('aria-invalid')).toBe('true');
  t.type('scope-include', 'good');
  t.type('scope-exclude', 'a'.repeat(95) + ',' + 'b'.repeat(94));
  await t.settle();
  expect(t.el.querySelector('[role=alert]')).toBeNull();
});

it('saves a normalised scope and reloads', async () => {
  const t = await setup();
  await t.click('Edit project scope for GL');
  t.type('scope-include', ' Team// ,\n\nb/cd-e.f_g\n');
  t.type('scope-exclude', '');
  await t.submit(1);
  const r = t.ctl.expectOne('/api/v1/sources/1/scope');
  expect(r.request.method).toBe('PUT');
  expect(r.request.body).toEqual({ include: ['team', 'b/cd-e.f_g'], exclude: [] });
  r.flush(null, { status: 204, statusText: 'x' });
  await flushReload(t);
  expect(t.q('[role=status]').textContent).toBe('Scope saved.');
  expect(t.el.querySelector('#scope-help')).toBeNull();
});

it('shows a failure and keeps the scope form when the server rejects it', async () => {
  const t = await setup();
  await t.click('Edit project scope for GL');
  await t.submit(1);
  t.ctl.expectOne('/api/v1/sources/1/scope').flush(null, FAIL);
  await t.settle();
  expect(t.q('[role=alert]').textContent).toContain('The server rejected the request');
  expect(t.el.querySelector('#scope-help')).not.toBeNull();
});

it('fills the scope form one rule per line, flags errors as scope and resets on cancel', async () => {
  const t = await setup(
    ['MANAGE_SOURCES'],
    [SRC({ projectInclude: ['a', 'b'], projectExclude: ['c', 'd'] })],
  );
  await t.click('Edit');
  await t.click('Edit project scope for GL');
  expect(t.q('#source-form-title').textContent?.trim()).toBe('New source endpoint');
  expect(t.q<HTMLTextAreaElement>('#scope-include').value).toBe('a\nb');
  expect(t.q<HTMLTextAreaElement>('#scope-exclude').value).toBe('c\nd');
  const g = t.f.componentInstance['scopeForm'];
  expect(g.controls.include.errors).toBeNull();
  t.type('scope-include', 'no way');
  expect(g.controls.include.errors).toEqual({ scope: true });
  await t.click('Cancel');
  expect(g.getRawValue()).toEqual({ include: '', exclude: '' });
});
