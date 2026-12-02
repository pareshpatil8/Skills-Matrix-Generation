import { provideHttpClient } from '@angular/common/http';
import {
  HttpTestingController,
  provideHttpClientTesting,
  TestRequest,
} from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from './app.routes';
import { SessionService } from './session';

const EFFECTIVE = (o = {}) => ({
  baseUrl: 'https://qwen.internal',
  transport: 'HTTPS',
  model: 'qwen-2.5',
  maxOutputTokens: 2048,
  connectTimeoutSeconds: 10,
  requestTimeoutSeconds: 120,
  ...o,
});
const MODEL = (o = {}) => ({
  baseUrl: 'https://qwen.internal',
  model: 'qwen-2.5',
  maxOutputTokens: 2048,
  connectTimeoutSeconds: 10,
  requestTimeoutSeconds: 120,
  maxConcurrency: 2,
  ...o,
});
const OVERVIEW = (o = {}) => ({
  plaintextHttpAllowed: false,
  applied: { version: null, appliedAt: null },
  primary: EFFECTIVE(),
  fallback: null,
  fallbackAuthority: null,
  fallbackMaxConcurrency: null,
  apiSlots: 2,
  workers: { workers: 3, cpuMax: 0.8, heapMax: 0.9 },
  versions: [],
  ...o,
});
const HEALTH = { transport: 'HTTPS', breaker: 'CLOSED', slotsInUse: 1, lastLatencyMs: 250 };
const FAIL = { status: 500, statusText: 'x' };
const CONFIG = '/api/v1/ai/config';
const HEALTH_URL = '/api/v1/ai/health';
const SAVE = '/api/v1/ai/config-versions';

async function open(overview: object = OVERVIEW(), health: object | null = HEALTH) {
  TestBed.configureTestingModule({
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const me = TestBed.inject(SessionService).load();
  ctl
    .expectOne('/api/v1/auth/me')
    .flush({ username: 'u', displayName: 'U', permissions: ['MANAGE_AI_CONFIG'] });
  await me;
  const h = await RouterTestingHarness.create('/ui-14');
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
  const load = async (o: object, hl: object | null) => {
    (await req(CONFIG)).flush(o);
    const r = await req(HEALTH_URL);
    if (hl) r.flush(hl);
    else r.flush(null, { status: 404, statusText: 'x' });
    await settle();
  };
  await load(overview, health);
  const q = <T extends HTMLElement>(s: string) => el().querySelector<T>(s)!;
  const norm = (s: string | null) => s!.replace(/\s+/g, ' ').trim();
  const alerts = () => [...el().querySelectorAll('[role=alert]')].map((a) => norm(a.textContent));
  const dl = (n: number) =>
    [...el().querySelectorAll('dl')[n].children].map((c) => norm(c.textContent)).join(' ');
  const type = async (id: string, v: string) => {
    const i = q<HTMLInputElement>('#' + id);
    i.value = v;
    i.dispatchEvent(new Event('input'));
    await settle();
  };
  const submit = async () => {
    q('form').dispatchEvent(new Event('submit'));
    await settle();
  };
  const invalid = (id: string) => q('#' + id).getAttribute('aria-invalid');
  return { h, ctl, el, q, alerts, dl, type, submit, invalid, req, load, settle, norm };
}

it('shows the effective adapters, health, resource settings and saved versions', async () => {
  const t = await open(
    OVERVIEW({
      applied: { version: 2, appliedAt: '2026-04-05T06:07:08Z' },
      versions: [
        {
          id: 2,
          config: {
            primary: MODEL(),
            fallback: MODEL({
              baseUrl: 'http://127.0.0.1:8080',
              model: 'small',
              maxConcurrency: 1,
            }),
            fallbackAuthority: 'SEMANTIC_QUALIFIED',
            credentialAlias: 'qwen-key',
          },
          createdBy: 'admin',
          createdAt: '2026-04-05T06:07:00Z',
        },
        {
          id: 1,
          config: {
            primary: MODEL(),
            fallback: null,
            fallbackAuthority: 'TRIAGE_ONLY',
            credentialAlias: null,
          },
          createdBy: 'ops',
          createdAt: '2026-04-01T00:00:00Z',
        },
      ],
    }),
  );
  expect(t.alerts()).toEqual([]);
  expect(t.norm(t.q('h2 + p').textContent)).toBe(
    'Applied now: saved version 2, applied 2026-04-05 06:07:08 UTC. A saved version reaches every instance within its refresh interval (30 s by default).',
  );
  expect(t.el().querySelector('[role=status]')).toBeNull();
  expect(t.q<HTMLButtonElement>('button[type=submit]').disabled).toBe(false);
  expect(t.q<HTMLInputElement>('#primary-baseUrl').value).toBe('https://');
  expect(t.q<HTMLInputElement>('#ai-alias').value).toBe('');
  expect(t.dl(0)).toBe(
    'Endpoint https://qwen.internal (HTTPS) Model ID qwen-2.5 Max output tokens 2048 Timeouts (connect / request) 10 s / 120 s',
  );
  expect(t.norm(t.el().querySelectorAll('h3')[1].nextElementSibling!.textContent)).toBe(
    'Not configured.',
  );
  expect(t.dl(1)).toBe(
    'Transport HTTPS Circuit breaker CLOSED Slots in use 1 of 2 Last latency 250 ms',
  );
  expect(t.dl(2)).toBe(
    'Primary API concurrency slots 2 Fallback concurrency not configured Fallback authority not configured Workers 3 Throttle limits (CPU / heap) 0.8 / 0.9',
  );
  const rows = [...t.el().querySelectorAll('tbody tr')].map((r) =>
    [...r.children].map((c) => t.norm(c.textContent)),
  );
  expect(rows).toEqual([
    [
      '#2',
      '2026-04-05 06:07',
      'admin',
      'qwen-2.5 at https://qwen.internal; 2048 tokens; 10 s / 120 s; concurrency 2',
      'small at http://127.0.0.1:8080; 2048 tokens; 10 s / 120 s; concurrency 1',
      'SEMANTIC_QUALIFIED',
      'qwen-key',
    ],
    [
      '#1',
      '2026-04-01 00:00',
      'ops',
      'qwen-2.5 at https://qwen.internal; 2048 tokens; 10 s / 120 s; concurrency 2',
      'none',
      'TRIAGE_ONLY',
      'none',
    ],
  ]);
  // Secrets are never asked for: no password field on the page.
  expect(t.el().querySelector('input[type=password]')).toBeNull();
});

it('warns about a plaintext primary and shows missing health, fallback settings and no versions', async () => {
  const t = await open(
    OVERVIEW({
      primary: EFFECTIVE({ baseUrl: 'http://qwen.internal', transport: 'HTTP (plaintext)' }),
      fallback: EFFECTIVE({
        baseUrl: 'http://localhost:8080',
        transport: 'HTTP (plaintext)',
        model: 'small',
      }),
      fallbackAuthority: 'TRIAGE_ONLY',
      fallbackMaxConcurrency: 1,
    }),
    null,
  );
  expect(t.alerts()).toEqual([
    'Qwen transport is HTTP (plaintext): prompts, source snippets and the API key cross the network unencrypted (D-06 risk exception).',
  ]);
  expect(t.norm(t.q('h2 + p').textContent)).toBe(
    'Applied now: the startup properties (no saved version applies). A saved version reaches every instance within its refresh interval (30 s by default).',
  );
  expect(t.dl(1)).toContain('Endpoint http://localhost:8080 (HTTP (plaintext)) Model ID small');
  expect(t.norm(t.q('h2:nth-of-type(2) + p').textContent)).toBe(
    'API health is unavailable: the primary adapter is not configured or did not answer.',
  );
  expect(t.dl(2)).toContain('Fallback concurrency 1 Fallback authority TRIAGE_ONLY');
  expect(t.norm(t.q('tbody').textContent)).toBe('No saved versions.');
});

it('validates a version before saving it', async () => {
  const t = await open();
  expect(t.invalid('primary-model')).toBe('false');
  expect(t.el().querySelector('#fallback-model')).toBeNull();
  await t.submit();
  t.ctl.expectNone(SAVE);
  expect(t.invalid('primary-baseUrl')).toBe('true');
  expect(t.invalid('primary-model')).toBe('true');
  expect(t.invalid('primary-maxOutputTokens')).toBe('false');
  for (const [url, bad] of [
    ['https://', 'true'],
    ['xhttps://a', 'true'],
    ['https://a b', 'true'],
    ['https://a', 'false'],
    ['http://a', 'false'],
  ]) {
    await t.type('primary-baseUrl', url);
    expect(t.invalid('primary-baseUrl')).toBe(bad);
  }
  await t.type('primary-maxConcurrency', '3');
  expect(t.invalid('primary-maxConcurrency')).toBe('true');
  await t.type('primary-maxOutputTokens', '');
  expect(t.invalid('primary-maxOutputTokens')).toBe('true');
});

it('warns about plain HTTP by rule: refused, allowed, or loopback-only for the fallback', async () => {
  const t = await open();
  const warnings = () => t.alerts().filter((a) => a.startsWith('Plain HTTP'));
  expect(warnings()).toEqual([]);
  await t.type('primary-baseUrl', 'http://qwen.internal');
  expect(warnings()).toEqual([
    'Plain HTTP is not encrypted. It is refused: smg.ai.qwen.allow-plaintext-http is not true.',
  ]);
  await t.type('primary-baseUrl', 'https://x/http://');
  expect(warnings()).toEqual([]);
  t.q<HTMLInputElement>('#ai-useFallback').click();
  await t.settle();
  expect(t.q<HTMLInputElement>('#fallback-model').disabled).toBe(false);
  await t.type('fallback-baseUrl', 'http://localhost:8080');
  expect(warnings()).toEqual([
    'Plain HTTP is not encrypted. It is accepted only for a loopback (localhost) fallback.',
  ]);

  t.h.fixture.destroy();
  TestBed.resetTestingModule();
  const allowed = await open(OVERVIEW({ plaintextHttpAllowed: true }));
  await allowed.type('primary-baseUrl', 'http://qwen.internal');
  expect(allowed.alerts()).toEqual([
    'Plain HTTP is not encrypted. This deployment allows it (smg.ai.qwen.allow-plaintext-http=true).',
  ]);
});

it('saves a primary-only version with the triage-only default and reloads', async () => {
  const t = await open();
  await t.type('primary-baseUrl', 'https://qwen.internal/v1');
  await t.type('primary-model', 'qwen-2.5');
  await t.submit();
  expect(t.q<HTMLButtonElement>('button[type=submit]').disabled).toBe(true);
  const r = await t.req(SAVE);
  expect(r.request.body).toEqual({
    primary: MODEL({ baseUrl: 'https://qwen.internal/v1' }),
    fallback: null,
    fallbackAuthority: 'TRIAGE_ONLY',
    credentialAlias: null,
  });
  r.flush({ id: 9 });
  await t.load(OVERVIEW(), null);
  expect(t.alerts()).toEqual([]);
  expect(t.norm(t.q('[role=status]').textContent)).toBe('Version #9 saved.');
  expect(t.norm(t.q('h2:nth-of-type(2) + p').textContent)).toContain('API health is unavailable');
  expect(t.q<HTMLButtonElement>('button[type=submit]').disabled).toBe(false);

  t.q<HTMLInputElement>('#ai-useFallback').click();
  await t.settle();
  t.q<HTMLInputElement>('#ai-useFallback').click(); // off again: the invalid, empty fallback is ignored
  await t.settle();
  await t.submit();
  expect((await t.req(SAVE)).request.body.fallback).toBeNull();
});

it('saves a fallback with its authority and alias, and shows the server reason on refusal', async () => {
  const t = await open();
  await t.type('primary-baseUrl', 'https://qwen.internal');
  await t.type('primary-model', 'qwen-2.5');
  t.q<HTMLInputElement>('#ai-useFallback').click();
  await t.settle();
  await t.type('fallback-baseUrl', 'http://fallback.internal');
  await t.type('fallback-model', 'small');
  const select = t.q<HTMLSelectElement>('#ai-authority');
  select.value = 'SEMANTIC_QUALIFIED';
  select.dispatchEvent(new Event('change'));
  await t.type('ai-alias', 'qwen-key');
  await t.submit();
  const r = await t.req(SAVE);
  expect(r.request.body).toEqual({
    primary: MODEL(),
    fallback: {
      ...MODEL({ baseUrl: 'http://fallback.internal', model: 'small' }),
      maxOutputTokens: 256,
      connectTimeoutSeconds: 5,
      requestTimeoutSeconds: 300,
      maxConcurrency: 1,
    },
    fallbackAuthority: 'SEMANTIC_QUALIFIED',
    credentialAlias: 'qwen-key',
  });
  r.flush({ detail: 'plaintext refused' }, { status: 400, statusText: 'x' });
  await t.settle();
  expect(t.alerts()).toContain('plaintext refused');
  expect(t.el().querySelector('[role=status]')).toBeNull();
  await t.submit();
  (await t.req(SAVE)).flush({ id: 3 });
  await t.load(OVERVIEW(), HEALTH);
  expect(t.alerts()).not.toContain('plaintext refused');
});

it('shows a load error', async () => {
  TestBed.configureTestingModule({
    providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting()],
  });
  const ctl = TestBed.inject(HttpTestingController);
  const me = TestBed.inject(SessionService).load();
  ctl
    .expectOne('/api/v1/auth/me')
    .flush({ username: 'u', displayName: 'U', permissions: ['MANAGE_AI_CONFIG'] });
  await me;
  const h = await RouterTestingHarness.create('/ui-14');
  ctl.expectOne(CONFIG).flush(null, FAIL);
  await vi.waitFor(() => ctl.expectOne(HEALTH_URL).flush(HEALTH));
  await vi.waitFor(() => {
    h.detectChanges();
    expect(h.routeNativeElement!.querySelector('[role=alert]')!.textContent).toBe(
      'Could not load the data. Reload the page to try again.',
    );
  });
  expect(h.routeNativeElement!.querySelector('form')).toBeNull();
});
