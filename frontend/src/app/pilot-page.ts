import { DatePipe } from '@angular/common';
import { HttpClient } from '@angular/common/http';
import { Component, computed, inject, signal } from '@angular/core';
import { FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { firstValueFrom } from 'rxjs';
import { Loader, LoadState, Pager, problem, proficiency } from './api';
import { SessionService } from './session';

interface Result {
  scoreId: number;
  developer: string;
  competency: string;
  scopeKey: string;
  evidenceState: string;
  proficiency: number | null;
  eci: number;
  lowConfidence: boolean;
  outcome: string | null;
  correctionNote: string | null;
  deviation: string | null;
  reviewer: string | null;
  reviewedAt: string | null;
}
interface Results {
  methodologyId: number | null;
  items: Result[];
  total: number;
  page: number;
  size: number;
}
interface Cohort {
  count: number;
  proficiency: number[];
  eci: number[];
  noEci: number;
}
interface Distribution {
  confident: Cohort;
  lowConfidence: Cohort;
  noScore: Record<string, number>;
}

// UI-17 (PR-F040, DRD §9.3): a sample of results with review outcomes and deviations, and distributions with the
// low-confidence (ECI capped by the methodology) and no-score cohorts reported separately.
@Component({
  imports: [LoadState, Pager, ReactiveFormsModule, DatePipe],
  selector: 'app-pilot-page',
  template: `
    <h1>Pilot validation workspace</h1>
    <app-load-state [loader]="ld" />
    <p>
      <label for="p-method">Methodology version</label>
      <select id="p-method" (change)="pick($any($event.target).value)">
        <option value="">Active version</option>
        @for (m of methods(); track m.id) {
          <option [value]="m.id">{{ m.name }} ({{ m.status }})</option>
        }
      </select>
    </p>
    @if (dist(); as d) {
      <h2>Distributions</h2>
      <p>
        Low-confidence results are those whose ECI the methodology capped; they are kept apart so
        averages do not mislead.
      </p>
      <table>
        <caption>
          Score and ECI distribution by cohort (count per bin)
        </caption>
        <thead>
          <tr>
            <th scope="col">Bin</th>
            <th scope="col">Proficiency, confident ({{ d.confident.count }})</th>
            <th scope="col">Proficiency, low confidence ({{ d.lowConfidence.count }})</th>
            <th scope="col">ECI bin</th>
            <th scope="col">ECI, confident</th>
            <th scope="col">ECI, low confidence</th>
          </tr>
        </thead>
        <tbody>
          @for (b of bins; track b) {
            <tr>
              <th scope="row">{{ b }}–{{ b + 1 }}</th>
              <td>{{ d.confident.proficiency[b] }}</td>
              <td>{{ d.lowConfidence.proficiency[b] }}</td>
              <td>{{ b * 10 }}–{{ b * 10 + 10 }}</td>
              <td>{{ d.confident.eci[b] }}</td>
              <td>{{ d.lowConfidence.eci[b] }}</td>
            </tr>
          }
        </tbody>
      </table>
      <p>
        Scored without an ECI (not in the ECI bins): confident {{ d.confident.noEci }}, low
        confidence {{ d.lowConfidence.noEci }}.
      </p>
      <h3>Results without a score</h3>
      <ul>
        @for (s of states(d); track s[0]) {
          <li>{{ s[0] }}: {{ s[1] }}</li>
        } @empty {
          <li>None.</li>
        }
      </ul>
    }
    @if (results(); as r) {
      <table>
        <caption>
          Sampled results ({{
            r.total
          }})
        </caption>
        <thead>
          <tr>
            <th scope="col">Developer</th>
            <th scope="col">Competency</th>
            <th scope="col">Scope</th>
            <th scope="col">Proficiency</th>
            <th scope="col">ECI</th>
            <th scope="col">Confidence</th>
            <th scope="col">Latest review</th>
            @if (canReview()) {
              <th scope="col">Actions</th>
            }
          </tr>
        </thead>
        <tbody>
          @for (x of r.items; track x.scoreId) {
            <tr>
              <th scope="row">{{ x.developer }}</th>
              <td>{{ x.competency }}</td>
              <td>{{ x.scopeKey }}</td>
              <td>{{ score(x) }}</td>
              <td>{{ x.eci }}</td>
              <td>{{ x.lowConfidence ? 'Low (ECI capped)' : 'Not capped' }}</td>
              <td>
                @if (x.outcome) {
                  {{ x.outcome }} by {{ x.reviewer }} on
                  {{ x.reviewedAt | date: 'yyyy-MM-dd' : 'UTC' }}. Correction:
                  {{ x.correctionNote ?? 'none' }}. Deviation: {{ x.deviation ?? 'none' }}.
                } @else {
                  Not reviewed
                }
              </td>
              @if (canReview()) {
                <td>
                  <button
                    type="button"
                    (click)="review(x)"
                    [attr.aria-label]="'Review ' + x.developer + ' ' + x.competency"
                  >
                    Review
                  </button>
                </td>
              }
            </tr>
          } @empty {
            <tr>
              <td [attr.colspan]="canReview() ? 8 : 7">No results for this methodology.</td>
            </tr>
          }
        </tbody>
      </table>
      <app-pager [page]="r" label="Result pages" (go)="loadResults($event)" />
    }
    @if (reviewing(); as x) {
      <form [formGroup]="form" (ngSubmit)="save(x)" novalidate aria-labelledby="p-form-title">
        <h2 id="p-form-title">Review {{ x.developer }}, {{ x.competency }}</h2>
        <p>
          <label for="p-outcome">Outcome</label>
          <select id="p-outcome" formControlName="outcome">
            <option value="AGREE">Agree</option>
            <option value="DISAGREE">Disagree</option>
          </select>
        </p>
        <p>
          <label for="p-note">Correction note (required when disagreeing)</label>
          <textarea
            id="p-note"
            formControlName="correctionNote"
            maxlength="1000"
            [attr.aria-invalid]="bad('correctionNote')"
          ></textarea>
        </p>
        <p>
          <label for="p-deviation"
            >Deviations observed (attribution, missing evidence, explanation)</label
          >
          <textarea id="p-deviation" formControlName="deviation" maxlength="1000"></textarea>
        </p>
        <button type="submit" [disabled]="busy()">Record review</button>
        <button type="button" (click)="reviewing.set(null)">Cancel</button>
      </form>
    }
    @if (message(); as m) {
      <p role="status">{{ m }}</p>
    }
    @if (failure(); as f) {
      <p role="alert">{{ f }}</p>
    }
  `,
})
export class PilotPage {
  private readonly http = inject(HttpClient);
  private readonly session = inject(SessionService);
  private readonly fb = inject(FormBuilder).nonNullable;
  protected readonly canReview = computed(() =>
    this.session.can(['MANAGE_METHODOLOGY', 'APPROVE_METHODOLOGY']),
  );
  protected readonly ld = new Loader();
  protected readonly bins = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9];
  protected readonly methods = signal<{ id: number; name: string; status: string }[]>([]);
  protected readonly dist = signal<Distribution | null>(null);
  protected readonly results = signal<Results | null>(null);
  protected readonly reviewing = signal<Result | null>(null);
  protected readonly message = signal('');
  protected readonly failure = signal('');
  protected readonly busy = signal(false);
  private method = '';
  protected readonly form = this.fb.group({
    outcome: ['AGREE'],
    correctionNote: [''],
    deviation: [''],
  });

  constructor() {
    void this.ld.run(async () => {
      this.methods.set(
        await this.ld.get<{ id: number; name: string; status: string }[]>('/api/v1/methodologies'),
      );
      await this.refresh();
    });
  }

  private scope(): Record<string, string> {
    return this.method ? { methodologyId: this.method } : {};
  }

  private async refresh() {
    this.dist.set(await this.ld.get<Distribution>('/api/v1/pilot/distribution', this.scope()));
    await this.fetch(0);
  }

  private async fetch(page: number) {
    this.results.set(
      await this.ld.get<Results>('/api/v1/pilot/results', { ...this.scope(), page, size: 20 }),
    );
  }

  protected pick(id: string) {
    this.method = id;
    this.reviewing.set(null);
    void this.ld.run(() => this.refresh());
  }

  protected loadResults(page: number) {
    void this.ld.run(() => this.fetch(page));
  }

  // The reason for a missing score is in the result's explanation (UI-05), not repeated here.
  protected score(x: Result) {
    return proficiency({ ...x, insufficientReason: null });
  }

  protected states(d: Distribution) {
    return Object.entries(d.noScore);
  }

  protected bad(name: 'correctionNote') {
    const c = this.form.controls[name];
    return c.touched && c.invalid;
  }

  protected review(x: Result) {
    this.message.set('');
    this.failure.set('');
    this.form.reset();
    this.reviewing.set(x);
  }

  protected async save(x: Result) {
    const v = this.form.getRawValue();
    const note = this.form.controls.correctionNote;
    note.setValidators(v.outcome === 'DISAGREE' ? Validators.required : null);
    note.updateValueAndValidity();
    this.form.markAllAsTouched();
    if (this.form.invalid) return;
    this.busy.set(true);
    this.failure.set('');
    try {
      await firstValueFrom(this.http.post('/api/v1/pilot/reviews', { scoreId: x.scoreId, ...v }));
      this.reviewing.set(null);
      this.message.set('Review recorded.');
      await this.ld.run(() => this.fetch(this.results()!.page));
    } catch (e) {
      this.failure.set(problem(e));
    }
    this.busy.set(false);
  }
}
