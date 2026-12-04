import { Component, computed, inject, signal } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { FormBuilder, ReactiveFormsModule, ValidatorFn, Validators } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { map } from 'rxjs';
import { fieldErrors, focusField, Loader, LoadState, runLabel } from './api';

interface RunDetail {
  id: number;
  runType: string;
  executionState: string;
  publicationState: string;
}

const LABELS: Record<string, string> = {
  name: 'Profile name',
  profileId: 'Profile id',
  developers: 'Developer ids',
  projects: 'Project ids',
  excludeDevelopers: 'Excluded developer ids',
  excludeProjects: 'Excluded project ids',
  from: 'From date',
};

const list = (t: string, sep: RegExp) => [
  ...new Set(
    t
      .split(sep)
      .map((x) => x.trim())
      .filter(Boolean),
  ),
];
const ids = (t: string) => list(t, /[\s,]/);
// The error value is only a marker: Angular drops empty error objects, so it needs one key.
const idList: ValidatorFn = (c) =>
  ids(c.value).every((x) => /^[1-9]\d{0,14}$/.test(x)) ? null : { ids: 1 };
const some = (l: string[], none: string) => (l.length ? l.join(', ') : none);

interface Value {
  name: string;
  profileId: string;
  runType: string;
  developers: string;
  projects: string;
  groups: string;
  excludeDevelopers: string;
  excludeProjects: string;
  window: string;
  from: string;
  to: string;
  scheduled: boolean;
}

const span = (v: Value) =>
  v.window === 'CUSTOM'
    ? { from: `${v.from}T00:00:00Z`, ...(v.to ? { to: `${v.to}T00:00:00Z` } : {}) }
    : v.window === 'ALL'
      ? {}
      : { months: Number(v.window) };
const windowText = (v: Value) =>
  v.window === 'CUSTOM'
    ? `from ${v.from || '(not set)'} ${v.to ? `to ${v.to}` : 'onwards'}`
    : v.window === 'ALL'
      ? 'all history'
      : `last ${v.window} months`;

const selectors = (v: Value) => ({
  groups: list(v.groups, /[\n,]/),
  projects: ids(v.projects).map(Number),
  developers: ids(v.developers).map(Number),
  excludeProjects: ids(v.excludeProjects).map(Number),
  excludeDevelopers: ids(v.excludeDevelopers).map(Number),
  scheduled: v.scheduled,
  ...span(v),
});

const scope = (v: Value) =>
  v.profileId ? { profileId: Number(v.profileId) } : { selectors: selectors(v) };

interface Estimate {
  projects: number;
  developers: number | null;
  sourceVersions: number;
  aiParts: number;
  reused: number;
  toAnalyse: number;
}

// UI-09 (PR-F003, PR-F007..F009, AT-02). The selector summary is typed text; the expected-work estimate is the
// server's read-only count for the scope, and the run freezes the resolved members on the server.
@Component({
  imports: [ReactiveFormsModule, LoadState, RouterLink],
  selector: 'app-assessment-launch-page',
  template: `
    <h1>Assessment launch</h1>
    <app-load-state [loader]="ld" />
    @if (message(); as m) {
      <p role="status">{{ m }}</p>
    }
    <form [formGroup]="form" novalidate aria-labelledby="scope-title">
      <h2 id="scope-title">Scope</h2>
      <p id="al-help">
        Fixed scope: list developer and project ids. Dynamic scope: list teams (GitLab group path
        prefixes) and exclusions; an empty list means every active developer or project. Ids are
        numbers separated by commas or spaces.
      </p>
      @if (errors().length) {
        <div role="alert">
          <p>Fix the following:</p>
          <ul>
            @for (e of errors(); track e.name) {
              <li>
                <a href="#" (click)="focus($event, 'al-' + e.name)">{{ e.text }}</a>
              </li>
            }
          </ul>
        </div>
      }
      <p>
        <label for="al-developers">Developer ids</label>
        <input
          id="al-developers"
          formControlName="developers"
          aria-describedby="al-help"
          [attr.aria-invalid]="bad('developers')"
        />
      </p>
      <p>
        <label for="al-projects">Project ids</label>
        <input
          id="al-projects"
          formControlName="projects"
          aria-describedby="al-help"
          [attr.aria-invalid]="bad('projects')"
        />
      </p>
      <p>
        <label for="al-groups">Teams (GitLab group paths, one per line)</label>
        <textarea id="al-groups" formControlName="groups" rows="3"></textarea>
      </p>
      <p>
        <label for="al-excludeDevelopers">Excluded developer ids</label>
        <input
          id="al-excludeDevelopers"
          formControlName="excludeDevelopers"
          aria-describedby="al-help"
          [attr.aria-invalid]="bad('excludeDevelopers')"
        />
      </p>
      <p>
        <label for="al-excludeProjects">Excluded project ids</label>
        <input
          id="al-excludeProjects"
          formControlName="excludeProjects"
          aria-describedby="al-help"
          [attr.aria-invalid]="bad('excludeProjects')"
        />
      </p>
      <p>
        <label for="al-window">History window</label>
        <select id="al-window" formControlName="window">
          <option value="ALL">All history</option>
          <option value="6">Last 6 months</option>
          <option value="12">Last 12 months</option>
          <option value="24">Last 24 months</option>
          <option value="CUSTOM">Custom range</option>
        </select>
      </p>
      @if (value().window === 'CUSTOM') {
        <p>
          <label for="al-from">From date (UTC)</label>
          <input
            id="al-from"
            type="date"
            formControlName="from"
            [attr.aria-invalid]="bad('from')"
          />
        </p>
        <p>
          <label for="al-to">To date (UTC, optional)</label>
          <input id="al-to" type="date" formControlName="to" />
        </p>
      }
      <p>
        <input id="al-scheduled" type="checkbox" formControlName="scheduled" />
        <label for="al-scheduled">Repeat as a scheduled delta run on every scheduler tick</label>
      </p>

      <h2>Selector summary</h2>
      <dl>
        @for (r of summary(); track r[0]) {
          <dt>{{ r[0] }}</dt>
          <dd>{{ r[1] }}</dd>
        }
      </dl>

      <h2>Profile</h2>
      <p>
        <label for="al-name">Profile name (new profile)</label>
        <input
          id="al-name"
          formControlName="name"
          maxlength="200"
          [attr.aria-invalid]="bad('name')"
        />
      </p>
      <p>
        <label for="al-profileId">Profile id (new version or run of a saved profile)</label>
        <input
          id="al-profileId"
          formControlName="profileId"
          inputmode="numeric"
          [attr.aria-invalid]="bad('profileId')"
        />
      </p>
      <button type="button" [disabled]="ld.loading()" (click)="createProfile()">
        Create profile
      </button>
      <button type="button" [disabled]="ld.loading()" (click)="addVersion()">
        Save as new version
      </button>

      <h2>Run</h2>
      <p>
        <label for="al-runType">Run type</label>
        <select id="al-runType" formControlName="runType">
          <option value="BASELINE">Baseline</option>
          <option value="TARGETED_DELTA">Targeted delta</option>
        </select>
      </p>
      <p>
        With a profile id the saved profile is run; without one the scope above is used for an ad
        hoc run.
      </p>
      <button type="button" [disabled]="ld.loading()" (click)="estimate()">Estimate work</button>
      <button type="button" [disabled]="ld.loading()" (click)="launch()">Launch run</button>
    </form>

    @if (expected(); as e) {
      <h2>Expected work</h2>
      <ul>
        <li>Projects in scope: {{ e.projects }}</li>
        <li>
          Developers:
          {{ e.developers ?? 'every contributor in scope (fixed after attribution)' }}
        </li>
        <li>Source versions already collected in the window: {{ e.sourceVersions }}</li>
        <li>
          Parts for AI analysis: {{ e.aiParts }}; covered by earlier analysis: {{ e.reused }}; still
          to analyse: {{ e.toAnalyse }}
        </li>
      </ul>
      <p>
        Counts only what is already collected. The launch first collects anything newer, so the work
        can be larger.
      </p>
    }

    @if (run(); as r) {
      <h2>Created run</h2>
      <dl>
        <dt>Run</dt>
        <dd>#{{ r.id }} {{ r.runType }}</dd>
        <dt>Execution</dt>
        <dd>{{ r.executionState }}</dd>
        <dt>Publication</dt>
        <dd>{{ r.publicationState }}: {{ label(r.publicationState) }}</dd>
      </dl>
      <a routerLink="/ui-02">Open the results in the management overview</a>
    }
  `,
})
export class AssessmentLaunchPage {
  protected readonly ld = new Loader();
  protected readonly label = runLabel;
  protected readonly focus = focusField;
  protected readonly message = signal('');
  protected readonly run = signal<RunDetail | null>(null);
  protected readonly expected = signal<Estimate | null>(null);
  private readonly fb = inject(FormBuilder).nonNullable;
  protected readonly form = this.fb.group({
    name: this.fb.control(''),
    profileId: this.fb.control('', Validators.pattern(/^[1-9]\d{0,14}$/)),
    runType: ['BASELINE'],
    developers: ['', idList],
    projects: ['', idList],
    groups: [''],
    excludeDevelopers: ['', idList],
    excludeProjects: ['', idList],
    window: ['ALL'],
    from: this.fb.control(''),
    to: this.fb.control(''),
    scheduled: [false],
  });
  protected readonly value = toSignal(
    this.form.valueChanges.pipe(map(() => this.form.getRawValue())),
    { initialValue: this.form.getRawValue() },
  );
  protected readonly summary = computed(() => {
    const v = this.value();
    return [
      ['Developers', some(ids(v.developers), 'every active developer')],
      ['Projects', some(ids(v.projects), 'every active project')],
      ['Teams', some(list(v.groups, /[\n,]/), 'all teams')],
      ['Excluded developers', some(ids(v.excludeDevelopers), 'none')],
      ['Excluded projects', some(ids(v.excludeProjects), 'none')],
      ['History window', windowText(v)],
      ['Scheduled', v.scheduled ? 'yes, repeats on every scheduler tick' : 'no'],
    ];
  });

  constructor() {
    // An estimate belongs to the scope it was asked for.
    this.form.valueChanges.subscribe(() => this.expected.set(null));
  }

  protected bad(name: string) {
    const c = this.form.controls[name as keyof typeof this.form.controls];
    return c.touched && c.invalid;
  }

  protected errors() {
    return fieldErrors(this.form, LABELS);
  }

  // The fields the action needs: the custom range needs its start, a missing one is flagged like any invalid field.
  private ok(needs: string[]) {
    this.form.markAllAsTouched();
    [...needs, ...(this.form.controls.window.value === 'CUSTOM' ? ['from'] : [])]
      .map((n) => this.form.get(n)!)
      .filter((c) => !c.value)
      .forEach((c) => c.setErrors({}));
    return this.form.valid;
  }

  private act(needs: string[], work: (v: Value) => Promise<string>) {
    this.message.set('');
    if (!this.ok(needs)) return Promise.resolve();
    return this.ld.run(
      async () => this.message.set(await work(this.form.getRawValue())),
      'The request was not accepted. Check the values and your permissions, then try again.',
    );
  }

  protected createProfile() {
    return this.act(['name'], async (v) => {
      const r = (await this.ld.write('POST', '/api/v1/assessment-profiles', {
        name: v.name,
        selectors: selectors(v),
      })) as { profileId: number; versionNo: number };
      this.form.controls.profileId.setValue(String(r.profileId));
      return `Profile #${r.profileId} created as version ${r.versionNo}.`;
    });
  }

  protected addVersion() {
    return this.act(['profileId'], async (v) => {
      const r = (await this.ld.write(
        'POST',
        `/api/v1/assessment-profiles/${v.profileId}/versions`,
        selectors(v),
      )) as { versionNo: number };
      return `Profile #${v.profileId} saved as version ${r.versionNo}.`;
    });
  }

  protected estimate() {
    return this.act([], async (v) => {
      this.expected.set(
        (await this.ld.write('POST', '/api/v1/assessment-runs/estimate', scope(v))) as Estimate,
      );
      return '';
    });
  }

  // DRD §11.1: kept across failed or unanswered attempts, so a retry returns the run already started.
  private launchKey = crypto.randomUUID();

  protected launch() {
    return this.act([], async (v) => {
      const body = { runType: v.runType, ...scope(v) };
      const { runId } = (await this.ld.write('POST', '/api/v1/assessment-runs', body, {
        'Idempotency-Key': this.launchKey,
      })) as { runId: number };
      this.launchKey = crypto.randomUUID();
      this.run.set(await this.ld.get<RunDetail>(`/api/v1/assessment-runs/${runId}`));
      return `Run #${runId} created.`;
    });
  }
}
