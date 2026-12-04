import { HttpClient } from '@angular/common/http';
import { Component, computed, inject, signal } from '@angular/core';
import { FormBuilder, ReactiveFormsModule, ValidatorFn, Validators } from '@angular/forms';
import { firstValueFrom } from 'rxjs';
import { SessionService } from './session';

export interface Source {
  id: number;
  kind: 'GITLAB' | 'SONARQUBE';
  name: string;
  baseUrl: string;
  credentialAliasId: number | null;
  credentialAlias: string | null;
  enabled: boolean;
  plaintextHttp: boolean;
  projectInclude: string[];
  projectExclude: string[];
}
export interface Credential {
  id: number;
  alias: string;
  keyId: string;
  createdAt: string;
  rotatedAt: string | null;
}
export interface TestResult {
  ok: boolean;
  version: string | null;
  edition: string | null;
  capabilities: string[] | null;
  error: string | null;
  detail?: string | null;
}

const LABELS: Record<string, string> = {
  name: 'Name',
  baseUrl: 'URL',
  secret: 'Secret',
  alias: 'Alias',
  credSecret: 'Secret',
  include: 'Include list',
  exclude: 'Exclude list',
};

// Mirrors the backend: GitLab group/project paths, trimmed, lower-case, no trailing "/", at most 190 characters joined.
const RULE = /^[a-z0-9_][a-z0-9_.-]*(\/[a-z0-9_][a-z0-9_.-]*)*$/;
const rules = (v: string) =>
  v
    .split(/[\n,]/)
    .map((r) => r.trim().toLowerCase().replace(/\/+$/, ''))
    .filter((r) => r !== '');
const scopeRules: ValidatorFn = (c) => {
  const r = rules(c.value);
  return r.every((x) => RULE.test(x)) && r.join(',').length <= 190 ? null : { scope: true };
};

// UI-11. Secrets are write-only: password inputs, never prefilled, cleared after every submit, never rendered.
@Component({
  imports: [ReactiveFormsModule],
  selector: 'app-sources-page',
  template: `
    <h1>Source administration</h1>
    @if (loadFailed()) {
      <p role="alert">Could not load sources or credentials. Reload the page to try again.</p>
    }
    @if (message(); as m) {
      <p role="status">{{ m }}</p>
    }
    @if (failure(); as f) {
      <p role="alert">{{ f }}</p>
    }

    <h2>Source endpoints</h2>
    <table>
      <caption>
        Source endpoints
      </caption>
      <thead>
        <tr>
          <th scope="col">Name</th>
          <th scope="col">Kind</th>
          <th scope="col">URL</th>
          <th scope="col">Enabled</th>
          <th scope="col">Alias</th>
          <th scope="col">Project scope</th>
          <th scope="col">Last test (this session)</th>
          @if (canEdit()) {
            <th scope="col">Actions</th>
          }
        </tr>
      </thead>
      <tbody>
        @for (s of sources(); track s.id) {
          <tr>
            <th scope="row">{{ s.name }}</th>
            <td>{{ s.kind }}</td>
            <td>
              {{ s.baseUrl }}
              @if (s.plaintextHttp) {
                <strong class="warn">HTTP: not encrypted</strong>
              }
            </td>
            <td>{{ s.enabled ? 'Yes' : 'No' }}</td>
            <td>{{ s.credentialAlias ?? 'none' }}</td>
            <td>
              @if (s.kind === 'GITLAB') {
                Include: {{ s.projectInclude.join(', ') || 'all visible projects' }}. Exclude:
                {{ s.projectExclude.join(', ') || 'none' }}.
              } @else {
                Not applicable
              }
            </td>
            <td>
              @if (results()[s.id]; as r) {
                @if (r.ok) {
                  OK: version {{ r.version }}, edition {{ r.edition ?? 'n/a' }}, capabilities:
                  {{ (r.capabilities ?? []).join(', ') || 'none' }}
                  @if (r.detail) {
                    <br />Warning: {{ r.detail }}
                  }
                } @else {
                  Failed: {{ r.error }}
                  @if (r.detail) {
                    <br />{{ r.detail }}
                  }
                }
              } @else {
                Not tested
              }
            </td>
            @if (canEdit()) {
              <td>
                <button type="button" (click)="edit(s)" [attr.aria-label]="'Edit ' + s.name">
                  Edit
                </button>
                @if (s.kind === 'GITLAB') {
                  <button
                    type="button"
                    (click)="editScope(s)"
                    [attr.aria-label]="'Edit project scope for ' + s.name"
                  >
                    Edit scope
                  </button>
                }
                <button
                  type="button"
                  (click)="test(s)"
                  [attr.aria-label]="'Test connection for ' + s.name"
                >
                  Test connection
                </button>
              </td>
            }
          </tr>
        } @empty {
          <tr>
            <td [attr.colspan]="canEdit() ? 8 : 7">No source endpoints.</td>
          </tr>
        }
      </tbody>
    </table>

    @if (canEdit()) {
      <form [formGroup]="form" (ngSubmit)="save()" novalidate aria-labelledby="source-form-title">
        <h2 id="source-form-title">
          {{ editing() ? 'Edit source endpoint' : 'New source endpoint' }}
        </h2>
        @if (errors(form).length) {
          <div role="alert" id="source-errors">
            <p>Fix the following:</p>
            <ul>
              @for (e of errors(form); track e.name) {
                <li>
                  <a [href]="'#src-' + e.name">{{ e.text }}</a>
                </li>
              }
            </ul>
          </div>
        }
        <p>
          <label for="src-name">Name</label>
          <input
            id="src-name"
            formControlName="name"
            maxlength="100"
            [attr.aria-invalid]="bad(form, 'name')"
          />
        </p>
        <p>
          <label for="src-kind">Kind</label>
          <select id="src-kind" formControlName="kind">
            <option value="GITLAB">GitLab</option>
            <option value="SONARQUBE">SonarQube</option>
          </select>
        </p>
        <p>
          <label for="src-baseUrl">URL (https recommended)</label>
          <input
            id="src-baseUrl"
            type="url"
            formControlName="baseUrl"
            maxlength="190"
            [attr.aria-invalid]="bad(form, 'baseUrl')"
          />
        </p>
        <p>
          <label for="src-alias">Credential alias</label>
          <select id="src-alias" formControlName="credentialAliasId">
            <option [ngValue]="null">None</option>
            @for (c of credentials(); track c.id) {
              <option [ngValue]="c.id">{{ c.alias }}</option>
            }
          </select>
        </p>
        <p>
          <input id="src-enabled" type="checkbox" formControlName="enabled" />
          <label for="src-enabled">Enabled</label>
        </p>
        @if (secretRequired()) {
          <p>
            <label for="src-secret"
              >Secret (required to bind an alias: new source, URL or alias change)</label
            >
            <input
              id="src-secret"
              type="password"
              formControlName="secret"
              autocomplete="new-password"
              maxlength="2048"
              [attr.aria-invalid]="bad(form, 'secret')"
            />
          </p>
        }
        <button type="submit" [disabled]="busy()">Save source</button>
        @if (editing()) {
          <button type="button" (click)="reset()">Cancel</button>
        }
      </form>
    }

    @if (scopeFor(); as sc) {
      <form
        [formGroup]="scopeForm"
        (ngSubmit)="saveScope()"
        novalidate
        aria-labelledby="scope-form-title"
      >
        <h2 id="scope-form-title">Project scope for {{ sc.name }}</h2>
        <p id="scope-help">
          One GitLab group or project path per line (commas also work), for example
          <code>team</code> or <code>team/sub/project</code>. A path covers its subgroups and
          projects. Matching ignores case and a trailing slash; wildcards are not supported. An
          empty include list means every project the token can see. Exclusion wins over inclusion.
          At most 190 characters per list. Changes apply from the next discovery run.
        </p>
        @if (errors(scopeForm).length) {
          <div role="alert">
            <p>Fix the following:</p>
            <ul>
              @for (e of errors(scopeForm); track e.name) {
                <li>
                  <a [href]="'#scope-' + e.name">{{ e.text }}</a>
                </li>
              }
            </ul>
          </div>
        }
        <p>
          <label for="scope-include">Include list</label>
          <textarea
            id="scope-include"
            formControlName="include"
            rows="4"
            aria-describedby="scope-help"
            [attr.aria-invalid]="bad(scopeForm, 'include')"
          ></textarea>
        </p>
        <p>
          <label for="scope-exclude">Exclude list</label>
          <textarea
            id="scope-exclude"
            formControlName="exclude"
            rows="4"
            aria-describedby="scope-help"
            [attr.aria-invalid]="bad(scopeForm, 'exclude')"
          ></textarea>
        </p>
        <button type="submit" [disabled]="busy()">Save scope</button>
        <button type="button" (click)="reset()">Cancel</button>
      </form>
    }

    <h2>Credential aliases</h2>
    @if (canEdit()) {
      <table>
        <caption>
          Credential aliases (secrets are never shown)
        </caption>
        <thead>
          <tr>
            <th scope="col">Alias</th>
            <th scope="col">Key</th>
            <th scope="col">Created</th>
            <th scope="col">Rotated</th>
            <th scope="col">Actions</th>
          </tr>
        </thead>
        <tbody>
          @for (c of credentials(); track c.id) {
            <tr>
              <th scope="row">{{ c.alias }}</th>
              <td>{{ c.keyId }}</td>
              <td>{{ c.createdAt }}</td>
              <td>{{ c.rotatedAt ?? 'never' }}</td>
              <td>
                <button
                  type="button"
                  (click)="rotate(c)"
                  [attr.aria-label]="'Rotate secret for ' + c.alias"
                >
                  Rotate secret
                </button>
              </td>
            </tr>
          } @empty {
            <tr>
              <td colspan="5">No credential aliases.</td>
            </tr>
          }
        </tbody>
      </table>
      <form
        [formGroup]="credForm"
        (ngSubmit)="saveCredential()"
        novalidate
        aria-labelledby="cred-form-title"
      >
        <h3 id="cred-form-title">{{ rotating() ? 'Rotate secret' : 'New credential alias' }}</h3>
        @if (errors(credForm).length) {
          <div role="alert">
            <p>Fix the following:</p>
            <ul>
              @for (e of errors(credForm); track e.name) {
                <li>
                  <a [href]="'#cred-' + e.name">{{ e.text }}</a>
                </li>
              }
            </ul>
          </div>
        }
        <p>
          <label for="cred-alias">Alias (letters, digits, . _ -)</label>
          <input
            id="cred-alias"
            formControlName="alias"
            maxlength="100"
            [attr.aria-invalid]="bad(credForm, 'alias')"
          />
        </p>
        <p>
          <label for="cred-credSecret">Secret</label>
          <input
            id="cred-credSecret"
            type="password"
            formControlName="credSecret"
            autocomplete="new-password"
            maxlength="2048"
            [attr.aria-invalid]="bad(credForm, 'credSecret')"
          />
        </p>
        <button type="submit" [disabled]="busy()">
          {{ rotating() ? 'Rotate secret' : 'Create alias' }}
        </button>
        @if (rotating()) {
          <button type="button" (click)="reset()">Cancel</button>
        }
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
export class SourcesPage {
  private readonly http = inject(HttpClient);
  private readonly session = inject(SessionService);
  protected readonly canEdit = computed(() => this.session.can(['MANAGE_SOURCES']));
  private readonly fb = inject(FormBuilder).nonNullable;

  protected readonly sources = signal<Source[]>([]);
  protected readonly credentials = signal<Credential[]>([]);
  protected readonly results = signal<Record<number, TestResult>>({});
  protected readonly editing = signal<Source | null>(null);
  protected readonly rotating = signal<Credential | null>(null);
  protected readonly scopeFor = signal<Source | null>(null);
  protected readonly loadFailed = signal(false);
  protected readonly failure = signal('');
  protected readonly message = signal('');
  protected readonly busy = signal(false);

  protected readonly form = this.fb.group({
    name: ['', [Validators.required, Validators.maxLength(100)]],
    kind: this.fb.control<Source['kind']>('GITLAB'),
    baseUrl: [
      'https://',
      [Validators.required, Validators.maxLength(190), Validators.pattern(/^https?:\/\/\S+$/)],
    ],
    credentialAliasId: this.fb.control<number | null>(null),
    enabled: [true],
    secret: this.fb.control(''),
  });
  protected readonly credForm = this.fb.group({
    alias: [
      '',
      [Validators.required, Validators.maxLength(100), Validators.pattern(/^[A-Za-z0-9._-]*$/)],
    ],
    credSecret: ['', [Validators.required, Validators.maxLength(2048)]],
  });
  protected readonly scopeForm = this.fb.group({
    include: ['', scopeRules],
    exclude: ['', scopeRules],
  });
  private readonly url = signal(this.form.controls.baseUrl.value);
  private readonly aliasId = signal(this.form.controls.credentialAliasId.value);

  // Editing the URL of an existing source needs the secret re-entered (a stored secret must not follow a new URL).
  // A bound alias needs its secret in the same request on create, URL change and alias change (never stored secret to a new host).
  protected readonly secretRequired = computed(() => {
    const e = this.editing();
    return (
      this.aliasId() !== null &&
      (e === null || this.url() !== e.baseUrl || this.aliasId() !== e.credentialAliasId)
    );
  });

  constructor() {
    this.form.controls.baseUrl.valueChanges.subscribe((v) => this.url.set(v));
    this.form.controls.credentialAliasId.valueChanges.subscribe((v) => this.aliasId.set(v));
    void this.load();
  }

  private async load() {
    try {
      const sources = await firstValueFrom(this.http.get<Source[]>('/api/v1/sources'));
      this.sources.set(sources);
      if (this.canEdit())
        this.credentials.set(
          await firstValueFrom(this.http.get<Credential[]>('/api/v1/credentials')),
        );
    } catch {
      this.loadFailed.set(true);
    }
  }

  protected bad(
    g: { controls: Record<string, { touched: boolean; invalid: boolean }> },
    name: string,
  ) {
    const c = g.controls[name];
    return c.touched && c.invalid;
  }

  protected errors(g: { controls: Record<string, { touched: boolean; invalid: boolean }> }) {
    return Object.keys(g.controls)
      .filter((n) => this.bad(g, n))
      .map((name) => ({ name, text: `${LABELS[name]} is missing or not valid.` }));
  }

  protected edit(s: Source) {
    this.reset();
    this.editing.set(s);
    this.form.reset({
      name: s.name,
      kind: s.kind,
      baseUrl: s.baseUrl,
      credentialAliasId: s.credentialAliasId,
      enabled: s.enabled,
    });
    this.form.controls.kind.disable();
  }

  protected editScope(s: Source) {
    this.reset();
    this.scopeFor.set(s);
    this.scopeForm.reset({
      include: s.projectInclude.join('\n'),
      exclude: s.projectExclude.join('\n'),
    });
  }

  protected rotate(c: Credential) {
    this.reset();
    this.rotating.set(c);
    this.credForm.reset({ alias: c.alias });
    this.credForm.controls.alias.disable();
  }

  protected reset() {
    this.editing.set(null);
    this.rotating.set(null);
    this.scopeFor.set(null);
    this.scopeForm.reset();
    this.form.reset();
    this.form.controls.kind.enable();
    this.credForm.reset();
    this.credForm.controls.alias.enable();
  }

  private async run(action: () => Promise<unknown>, done: string) {
    this.busy.set(true);
    this.failure.set('');
    this.message.set('');
    try {
      await action();
      this.message.set(done);
      this.reset();
      await this.load();
    } catch {
      this.failure.set(
        'The server rejected the request. Check the values and your permissions, then try again.',
      );
    }
    this.busy.set(false);
  }

  protected async save() {
    const { secret, kind, ...f } = this.form.getRawValue();
    this.form.controls.secret.setValidators(this.secretRequired() ? Validators.required : null);
    this.form.controls.secret.updateValueAndValidity();
    this.form.markAllAsTouched();
    if (this.form.invalid) return;
    const e = this.editing();
    const body = this.secretRequired() ? { ...f, secret } : f;
    await this.run(
      () =>
        firstValueFrom(
          e
            ? this.http.put(`/api/v1/sources/${e.id}`, body)
            : this.http.post('/api/v1/sources', { kind, ...body }),
        ),
      'Source saved.',
    );
  }

  protected async saveScope() {
    this.scopeForm.markAllAsTouched();
    if (this.scopeForm.invalid) return;
    const s = this.scopeFor()!;
    const { include, exclude } = this.scopeForm.getRawValue();
    await this.run(
      () =>
        firstValueFrom(
          this.http.put(`/api/v1/sources/${s.id}/scope`, {
            include: rules(include),
            exclude: rules(exclude),
          }),
        ),
      'Scope saved.',
    );
  }

  protected async saveCredential() {
    this.credForm.markAllAsTouched();
    if (this.credForm.invalid) return;
    const { alias, credSecret: secret } = this.credForm.getRawValue();
    const r = this.rotating();
    await this.run(
      () =>
        firstValueFrom(
          r
            ? this.http.put(`/api/v1/credentials/${r.id}/secret`, { secret })
            : this.http.post('/api/v1/credentials', { alias, secret }),
        ),
      r ? 'Secret rotated.' : 'Alias created.',
    );
  }

  protected async test(s: Source) {
    this.failure.set('');
    try {
      const r = await firstValueFrom(
        this.http.post<TestResult>(`/api/v1/sources/${s.id}/test`, null),
      );
      this.results.update((m) => ({ ...m, [s.id]: r }));
    } catch {
      this.failure.set(`Connection test for ${s.name} could not be run.`);
    }
  }
}
