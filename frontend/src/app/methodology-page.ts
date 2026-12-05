import { DatePipe } from '@angular/common';
import { HttpClient } from '@angular/common/http';
import { Component, computed, inject, signal } from '@angular/core';
import { FormControl, ReactiveFormsModule, Validators } from '@angular/forms';
import { firstValueFrom } from 'rxjs';
import { Loader, LoadState, problem } from './api';
import { SessionService } from './session';

interface Version {
  id: number;
  name: string;
  status: string;
  taxonomyVersionId: number;
  mappingRuleVersion: string;
  activatedAt: string | null;
}
interface Level {
  technology: string;
  level: number;
  label: string;
  interpretation: string;
}
interface Detail {
  version: Version;
  params: { experimental?: boolean };
  levels: Level[];
  decisions: {
    decision: string;
    approver: string;
    decidedAt: string;
    rationale: string | null;
    sampleReviewRef: string | null;
  }[];
}

const text = (max: number) => new FormControl('', [Validators.required, Validators.maxLength(max)]);

// UI-13 (PR-F041): versions, DRAFT copies and edits validated by the server, submit, and four-eyes approval that
// needs a recorded sampled-validation reference. Only an approved version becomes ACTIVE. PR-F057: each version
// carries its 0-10 level descriptors ("*" generic, or per technology code), edited as a whole set on a DRAFT.
@Component({
  imports: [LoadState, ReactiveFormsModule, DatePipe],
  selector: 'app-methodology-page',
  template: `
    <h1>Methodology studio</h1>
    <p>
      A version becomes active only after submission and approval, by someone else, on a recorded
      sample review.
    </p>
    <app-load-state [loader]="ld" />
    @if (message(); as m) {
      <p role="status">{{ m }}</p>
    }
    @if (failure(); as f) {
      <p role="alert">{{ f }}</p>
    }
    <table>
      <caption>
        Methodology versions
      </caption>
      <thead>
        <tr>
          <th scope="col">Name</th>
          <th scope="col">State</th>
          <th scope="col">Taxonomy version</th>
          <th scope="col">Mapping rules</th>
          <th scope="col">Activated (UTC)</th>
          <th scope="col">Actions</th>
        </tr>
      </thead>
      <tbody>
        @for (v of versions(); track v.id) {
          <tr>
            <th scope="row">{{ v.name }}</th>
            <td>{{ v.status }}</td>
            <td>#{{ v.taxonomyVersionId }}</td>
            <td>{{ v.mappingRuleVersion }}</td>
            <td>{{ (v.activatedAt | date: 'yyyy-MM-dd HH:mm' : 'UTC') ?? 'never' }}</td>
            <td>
              <button type="button" (click)="open(v.id)" [attr.aria-label]="'Open ' + v.name">
                Open
              </button>
            </td>
          </tr>
        } @empty {
          <tr>
            <td colspan="6">No methodology versions.</td>
          </tr>
        }
      </tbody>
    </table>

    @if (selected(); as d) {
      <h2>{{ d.version.name }} ({{ d.version.status }})</h2>
      <h3>Decisions</h3>
      <ul>
        @for (x of d.decisions; track $index) {
          <li>
            {{ x.decision }} by {{ x.approver }} on
            {{ x.decidedAt | date: 'yyyy-MM-dd HH:mm' : 'UTC' }}:
            {{ x.sampleReviewRef ?? x.rationale }}
          </li>
        } @empty {
          <li>No decisions recorded.</li>
        }
      </ul>

      @if (canManage() && d.version.status === 'DRAFT') {
        <form (submit)="$event.preventDefault(); save(d)" novalidate>
          <p>
            <label for="m-params"
              >Parameters (JSON: rules, gates, weights, ECI caps, minimum attribution)</label
            >
            <textarea id="m-params" rows="20" cols="80" [formControl]="params"></textarea>
          </p>
          <button type="submit" [disabled]="busy()">Save parameters</button>
          <button type="button" [disabled]="busy()" (click)="submit(d)">Submit for approval</button>
        </form>
      } @else {
        <pre aria-label="Parameters">{{ params.value }}</pre>
      }

      <table>
        <caption>
          Level descriptors{{
            d.params.experimental ? ' (Experimental until SME approval)' : ''
          }}
        </caption>
        <thead>
          <tr>
            <th scope="col">Technology</th>
            <th scope="col">Level</th>
            <th scope="col">Descriptor</th>
            <th scope="col">Interpretation</th>
          </tr>
        </thead>
        <tbody>
          @for (l of d.levels; track $index) {
            <tr>
              <td>{{ l.technology }}</td>
              <th scope="row">{{ l.level }}</th>
              <td>{{ l.label }}</td>
              <td>{{ l.interpretation }}</td>
            </tr>
          } @empty {
            <tr>
              <td colspan="4">No level descriptors.</td>
            </tr>
          }
        </tbody>
      </table>
      @if (canManage() && d.version.status === 'DRAFT') {
        <form (submit)="$event.preventDefault(); saveLevels(d)" novalidate>
          <p>
            <label for="m-levels"
              >Level descriptors (JSON list of technology, level 0-10, label, interpretation; "*" is
              the generic set, every set covers 0-10)</label
            >
            <textarea id="m-levels" rows="20" cols="80" [formControl]="levels"></textarea>
          </p>
          <button type="submit" [disabled]="busy()">Save level descriptors</button>
        </form>
      }

      @if (canApprove() && d.version.status === 'PENDING') {
        <form (submit)="$event.preventDefault(); approve(d)" novalidate>
          <p>
            <label for="m-sample">Sample review reference (for example the pilot review set)</label>
            <input
              id="m-sample"
              maxlength="500"
              [formControl]="sample"
              [attr.aria-invalid]="bad(sample)"
            />
          </p>
          <button type="submit" [disabled]="busy()">Approve and activate</button>
        </form>
        <form (submit)="$event.preventDefault(); reject(d)" novalidate>
          <p>
            <label for="m-rationale">Rejection rationale</label>
            <textarea
              id="m-rationale"
              maxlength="1000"
              [formControl]="rationale"
              [attr.aria-invalid]="bad(rationale)"
            ></textarea>
          </p>
          <button type="submit" [disabled]="busy()">Reject</button>
        </form>
      }

      @if (canManage()) {
        <form (submit)="$event.preventDefault(); draft(d)" novalidate>
          <p>
            <label for="m-name">New draft name (copies this version)</label>
            <input
              id="m-name"
              maxlength="100"
              [formControl]="name"
              [attr.aria-invalid]="bad(name)"
            />
          </p>
          <button type="submit" [disabled]="busy()">Create draft</button>
        </form>
      }
    }
  `,
})
export class MethodologyPage {
  private readonly http = inject(HttpClient);
  private readonly session = inject(SessionService);
  protected readonly canManage = computed(() => this.session.can(['MANAGE_METHODOLOGY']));
  protected readonly canApprove = computed(() => this.session.can(['APPROVE_METHODOLOGY']));
  protected readonly ld = new Loader();
  protected readonly versions = signal<Version[]>([]);
  protected readonly selected = signal<Detail | null>(null);
  protected readonly message = signal('');
  protected readonly failure = signal('');
  protected readonly busy = signal(false);
  protected readonly params = new FormControl();
  protected readonly levels = new FormControl();
  protected readonly sample = text(500);
  protected readonly rationale = text(1000);
  protected readonly name = text(100);

  constructor() {
    void this.ld.run(() => this.list());
  }

  private async list() {
    this.versions.set(await this.ld.get<Version[]>('/api/v1/methodologies'));
  }

  protected bad(c: FormControl<string | null>) {
    return c.touched && c.invalid;
  }

  protected open(id: number) {
    this.message.set('');
    this.failure.set('');
    void this.ld.run(() => this.load(id));
  }

  private async load(id: number) {
    const d = await this.ld.get<Detail>(`/api/v1/methodologies/${id}`);
    this.selected.set(d);
    this.params.setValue(JSON.stringify(d.params, null, 2));
    this.levels.setValue(JSON.stringify(d.levels, null, 2));
  }

  // Runs a change, then reloads the list and shows the version the change returns.
  private async act(work: () => Promise<number>, done: string) {
    this.busy.set(true);
    this.failure.set('');
    this.message.set('');
    try {
      const id = await work();
      await this.list();
      await this.load(id);
      this.message.set(done);
    } catch (e) {
      this.failure.set(problem(e));
    }
    this.busy.set(false);
  }

  private async post(url: string, body: unknown, id: number) {
    await firstValueFrom(this.http.post(url, body));
    return id;
  }

  protected save(d: Detail) {
    this.put(d, 'params', this.params.value, (b) => b, 'parameters', 'Parameters saved.');
  }

  protected saveLevels(d: Detail) {
    const wrap = (levels: unknown) => ({ levels });
    this.put(d, 'levels', this.levels.value, wrap, 'level descriptors', 'Level descriptors saved.');
  }

  private put(
    d: Detail,
    path: string,
    json: string,
    wrap: (b: unknown) => unknown,
    what: string,
    done: string,
  ) {
    let body: unknown;
    try {
      body = JSON.parse(json);
    } catch {
      this.failure.set(`The ${what} are not valid JSON.`);
      return;
    }
    const id = d.version.id;
    void this.act(async () => {
      await firstValueFrom(this.http.put(`/api/v1/methodologies/${id}/${path}`, wrap(body)));
      return id;
    }, done);
  }

  protected submit(d: Detail) {
    const id = d.version.id;
    void this.act(
      () => this.post(`/api/v1/methodologies/${id}/submit`, null, id),
      'Submitted for approval.',
    );
  }

  private valid(c: FormControl<string | null>) {
    c.markAsTouched();
    return c.valid;
  }

  protected approve(d: Detail) {
    if (!this.valid(this.sample)) return;
    const id = d.version.id;
    void this.act(
      () =>
        this.post(
          `/api/v1/methodologies/${id}/approve`,
          { sampleReviewRef: this.sample.value },
          id,
        ),
      'Approved and activated.',
    );
  }

  protected reject(d: Detail) {
    if (!this.valid(this.rationale)) return;
    const id = d.version.id;
    void this.act(
      () =>
        this.post(`/api/v1/methodologies/${id}/reject`, { rationale: this.rationale.value }, id),
      'Rejected: the version is a draft again.',
    );
  }

  protected draft(d: Detail) {
    if (!this.valid(this.name)) return;
    void this.act(
      async () =>
        (
          await firstValueFrom(
            this.http.post<{ id: number }>('/api/v1/methodologies', {
              sourceId: d.version.id,
              name: this.name.value,
            }),
          )
        ).id,
      'Draft created.',
    );
  }
}
