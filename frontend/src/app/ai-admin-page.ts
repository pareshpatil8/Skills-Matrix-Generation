import { DatePipe } from '@angular/common';
import { HttpClient } from '@angular/common/http';
import { Component, inject, signal } from '@angular/core';
import { FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { firstValueFrom } from 'rxjs';
import { Loader, LoadState, problem } from './api';

interface Model {
  baseUrl: string;
  model: string;
  maxOutputTokens: number;
  connectTimeoutSeconds: number;
  requestTimeoutSeconds: number;
  maxConcurrency: number;
}
interface Effective {
  baseUrl: string;
  transport: string;
  model: string;
  maxOutputTokens: number;
  connectTimeoutSeconds: number;
  requestTimeoutSeconds: number;
}
interface Version {
  id: number;
  config: {
    primary: Model;
    fallback: Model | null;
    fallbackAuthority: string;
    credentialAlias: string | null;
  };
  createdBy: string;
  createdAt: string;
}
interface Overview {
  plaintextHttpAllowed: boolean;
  applied: { version: number | null; appliedAt: string | null };
  primary: Effective | null;
  fallback: Effective | null;
  fallbackAuthority: string | null;
  fallbackMaxConcurrency: number | null;
  apiSlots: number;
  workers: { workers: number; cpuMax: number; heapMax: number };
  versions: Version[];
}
interface Health {
  transport: string;
  breaker: string;
  slotsInUse: number;
  lastLatencyMs: number | null;
}

const plaintext = (url: string) => url.startsWith('http://');

// UI-14 (DRD §7.2, CR-02, D-06). Secrets never cross the UI: the API key is named by its credential alias only.
// A saved version is insert-only and audited; the running adapter keeps its deployed settings until redeployed.
@Component({
  imports: [LoadState, ReactiveFormsModule, DatePipe],
  selector: 'app-ai-admin-page',
  template: `
    <h1>AI/resource administration</h1>
    <app-load-state [loader]="ld" />
    @if (data(); as d) {
      @if (d.primary?.transport === 'HTTP (plaintext)') {
        <p role="alert" class="warn">
          Qwen transport is HTTP (plaintext): prompts, source snippets and the API key cross the
          network unencrypted (D-06 risk exception).
        </p>
      }
      <h2>Effective adapters</h2>
      <p>
        Applied now:
        @if (d.applied.version !== null) {
          saved version {{ d.applied.version }}, applied
          {{ d.applied.appliedAt | date: 'yyyy-MM-dd HH:mm:ss' : 'UTC' }} UTC.
        } @else {
          the startup properties (no saved version applies).
        }
        A saved version reaches every instance within its refresh interval (30 s by default).
      </p>
      @for (
        row of [
          ['Primary (Qwen)', d.primary],
          ['Fallback', d.fallback],
        ];
        track $index
      ) {
        <h3>{{ row[0] }}</h3>
        @if (asEffective(row[1]); as e) {
          <dl>
            <dt>Endpoint</dt>
            <dd>{{ e.baseUrl }} ({{ e.transport }})</dd>
            <dt>Model ID</dt>
            <dd>{{ e.model }}</dd>
            <dt>Max output tokens</dt>
            <dd>{{ e.maxOutputTokens }}</dd>
            <dt>Timeouts (connect / request)</dt>
            <dd>{{ e.connectTimeoutSeconds }} s / {{ e.requestTimeoutSeconds }} s</dd>
          </dl>
        } @else {
          <p>Not configured.</p>
        }
      }
      <h2>API health</h2>
      @if (health(); as h) {
        <dl>
          <dt>Transport</dt>
          <dd>{{ h.transport }}</dd>
          <dt>Circuit breaker</dt>
          <dd>{{ h.breaker }}</dd>
          <dt>Slots in use</dt>
          <dd>{{ h.slotsInUse }} of {{ d.apiSlots }}</dd>
          <dt>Last latency</dt>
          <dd>{{ h.lastLatencyMs === null ? 'none yet' : h.lastLatencyMs + ' ms' }}</dd>
        </dl>
      } @else {
        <p>API health is unavailable: the primary adapter is not configured or did not answer.</p>
      }
      <h2>Resource settings</h2>
      <dl>
        <dt>Primary API concurrency slots</dt>
        <dd>{{ d.apiSlots }}</dd>
        <dt>Fallback concurrency</dt>
        <dd>{{ d.fallbackMaxConcurrency ?? 'not configured' }}</dd>
        <dt>Fallback authority</dt>
        <dd>{{ d.fallbackAuthority ?? 'not configured' }}</dd>
        <dt>Workers</dt>
        <dd>{{ d.workers.workers }}</dd>
        <dt>Throttle limits (CPU / heap)</dt>
        <dd>{{ d.workers.cpuMax }} / {{ d.workers.heapMax }}</dd>
      </dl>

      <table>
        <caption>
          Saved configuration versions (newest first; never changed once saved)
        </caption>
        <thead>
          <tr>
            <th scope="col">Version</th>
            <th scope="col">Saved (UTC)</th>
            <th scope="col">By</th>
            <th scope="col">Primary</th>
            <th scope="col">Fallback</th>
            <th scope="col">Fallback authority</th>
            <th scope="col">Credential alias</th>
          </tr>
        </thead>
        <tbody>
          @for (v of d.versions; track v.id) {
            <tr>
              <th scope="row">#{{ v.id }}</th>
              <td>{{ v.createdAt | date: 'yyyy-MM-dd HH:mm' : 'UTC' }}</td>
              <td>{{ v.createdBy }}</td>
              <td>{{ describe(v.config.primary) }}</td>
              <td>{{ v.config.fallback ? describe(v.config.fallback) : 'none' }}</td>
              <td>{{ v.config.fallbackAuthority }}</td>
              <td>{{ v.config.credentialAlias ?? 'none' }}</td>
            </tr>
          } @empty {
            <tr>
              <td colspan="7">No saved versions.</td>
            </tr>
          }
        </tbody>
      </table>

      <form [formGroup]="form" (ngSubmit)="save()" novalidate aria-labelledby="ai-form-title">
        <h2 id="ai-form-title">New configuration version</h2>
        @if (message(); as m) {
          <p role="status">{{ m }}</p>
        }
        @if (failure(); as f) {
          <p role="alert">{{ f }}</p>
        }
        @for (g of groups; track g.key) {
          @if (g.key === 'primary' || form.controls.useFallback.value) {
            <fieldset [formGroupName]="g.key">
              <legend>{{ g.legend }}</legend>
              @for (f of fields; track f.name) {
                <p>
                  <label [for]="g.key + '-' + f.name">{{ f.label }}</label>
                  <input
                    [id]="g.key + '-' + f.name"
                    [type]="f.type"
                    [formControlName]="f.name"
                    [attr.aria-invalid]="bad(g.key, f.name)"
                  />
                </p>
              }
              @if (plain(g.key)) {
                <p role="alert" class="warn">
                  Plain HTTP is not encrypted.
                  {{
                    g.key === 'fallback'
                      ? 'It is accepted only for a loopback (localhost) fallback.'
                      : d.plaintextHttpAllowed
                        ? 'This deployment allows it (smg.ai.qwen.allow-plaintext-http=true).'
                        : 'It is refused: smg.ai.qwen.allow-plaintext-http is not true.'
                  }}
                </p>
              }
            </fieldset>
          }
        }
        <p>
          <input id="ai-useFallback" type="checkbox" formControlName="useFallback" />
          <label for="ai-useFallback">Configure a fallback model</label>
        </p>
        <p>
          <label for="ai-authority">Fallback authority</label>
          <select id="ai-authority" formControlName="fallbackAuthority">
            <option value="TRIAGE_ONLY">Triage only (default)</option>
            <option value="SEMANTIC_QUALIFIED">Semantic, qualified by benchmark</option>
          </select>
        </p>
        <p>
          <label for="ai-alias"
            >API key credential alias (the secret itself is managed under source
            administration)</label
          >
          <input id="ai-alias" formControlName="credentialAlias" maxlength="100" />
        </p>
        <button type="submit" [disabled]="busy()">Save version</button>
      </form>
    }
  `,
  styles: `
    .warn {
      background: #fff3cd;
      color: #5c4400;
      border: 1px solid #5c4400;
      padding: 0 0.25rem;
    }
  `,
})
export class AiAdminPage {
  private readonly http = inject(HttpClient);
  private readonly fb = inject(FormBuilder).nonNullable;
  protected readonly ld = new Loader();
  protected readonly data = signal<Overview | null>(null);
  protected readonly health = signal<Health | null>(null);
  protected readonly message = signal('');
  protected readonly failure = signal('');
  protected readonly busy = signal(false);
  protected readonly groups = [
    { key: 'primary', legend: 'Primary model (Qwen)' },
    { key: 'fallback', legend: 'Fallback model' },
  ] as const;
  protected readonly fields = [
    { name: 'baseUrl', label: 'Endpoint URL', type: 'url' },
    { name: 'model', label: 'Model ID', type: 'text' },
    { name: 'maxOutputTokens', label: 'Max output tokens', type: 'number' },
    { name: 'connectTimeoutSeconds', label: 'Connect timeout (seconds)', type: 'number' },
    { name: 'requestTimeoutSeconds', label: 'Request timeout (seconds)', type: 'number' },
    { name: 'maxConcurrency', label: 'Max concurrency', type: 'number' },
  ] as const;

  private model(
    maxOut: number,
    connect: number,
    request: number,
    concurrency: number,
    maxConcurrency: number,
  ) {
    const range = (max: number) => [Validators.required, Validators.min(1), Validators.max(max)];
    return this.fb.group({
      baseUrl: [
        'https://',
        [Validators.required, Validators.maxLength(190), Validators.pattern(/^https?:\/\/\S+$/)],
      ],
      model: ['', [Validators.required, Validators.maxLength(128)]],
      maxOutputTokens: [maxOut, range(1_000_000)],
      connectTimeoutSeconds: [connect, range(3600)],
      requestTimeoutSeconds: [request, range(3600)],
      maxConcurrency: [concurrency, range(maxConcurrency)],
    });
  }

  protected readonly form = this.fb.group({
    primary: this.model(2048, 10, 120, 2, 2),
    fallback: this.model(256, 5, 300, 1, 999),
    useFallback: false,
    fallbackAuthority: ['TRIAGE_ONLY'],
    credentialAlias: '',
  });

  constructor() {
    const fallback = this.form.controls.fallback;
    fallback.disable();
    this.form.controls.useFallback.valueChanges.subscribe((on) =>
      on ? fallback.enable() : fallback.disable(),
    );
    void this.load();
  }

  private async load() {
    await this.ld.run(async () => this.data.set(await this.ld.get<Overview>('/api/v1/ai/config')));
    try {
      this.health.set(await this.ld.get<Health>('/api/v1/ai/health'));
    } catch {
      this.health.set(null);
    }
  }

  protected asEffective(v: unknown) {
    return v as Effective | null;
  }

  protected describe(m: Model) {
    return `${m.model} at ${m.baseUrl}; ${m.maxOutputTokens} tokens; ${m.connectTimeoutSeconds} s / ${m.requestTimeoutSeconds} s; concurrency ${m.maxConcurrency}`;
  }

  protected plain(group: 'primary' | 'fallback') {
    return plaintext(this.form.controls[group].controls.baseUrl.value);
  }

  protected bad(group: 'primary' | 'fallback', name: string) {
    const c = this.form.controls[group].get(name)!;
    return c.touched && c.invalid;
  }

  protected async save() {
    const { useFallback, primary, fallback, fallbackAuthority, credentialAlias } =
      this.form.getRawValue();
    this.form.markAllAsTouched();
    if (this.form.invalid) return;
    this.busy.set(true);
    this.message.set('');
    this.failure.set('');
    try {
      const r = await firstValueFrom(
        this.http.post<{ id: number }>('/api/v1/ai/config-versions', {
          primary,
          fallback: useFallback ? fallback : null,
          fallbackAuthority,
          credentialAlias: credentialAlias || null,
        }),
      );
      this.message.set(`Version #${r.id} saved.`);
      await this.load();
    } catch (e) {
      this.failure.set(problem(e));
    }
    this.busy.set(false);
  }
}
