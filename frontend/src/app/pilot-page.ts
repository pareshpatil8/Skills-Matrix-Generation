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

interface Metric {
  successes: number;
  total: number;
  rate: number | null;
  low: number | null;
  high: number | null;
  target: number;
}
interface Scope {
  technology: string;
  precision: Metric;
  attribution: Metric;
  withinOne: Metric;
}
interface Calibration {
  adjudicated: number;
  overall: Scope;
  byTechnology: Scope[];
  falsePositives: {
    scoreId: number;
    technology: string;
    developer: string;
    competency: string;
    note: string;
  }[];
  targetsStatus: string;
}

const pct = (x: number) => `${(x * 100).toFixed(1)}%`;
const tri = (v: string) => (v === '' ? null : v === 'true');

// UI-17 (PR-F040, DRD §9.3): a sample of results with review outcomes and deviations, and distributions with the
// low-confidence (ECI capped by the methodology) and no-score cohorts reported separately. PR-F058: adjudicated
// reference on a review and the calibration report (denominators, Wilson 95% intervals, false positives, CSV).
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
    <h2>Calibration report</h2>
    <p>
      <button type="button" (click)="loadCalibration()">Load calibration report</button>
      @if (canExport()) {
        <button type="button" (click)="exportCalibration()">Export calibration CSV</button>
      }
    </p>
    @if (cal(); as c) {
      <table>
        <caption>
          Calibration on
          {{
            c.adjudicated
          }}
          adjudicated results (95% Wilson intervals)
        </caption>
        <thead>
          <tr>
            <th scope="col">Technology</th>
            <th scope="col">Precision of accepted claims</th>
            <th scope="col">Attribution accuracy</th>
            <th scope="col">Within ±1 of reference</th>
          </tr>
        </thead>
        <tbody>
          @for (t of scopes(c); track t.technology) {
            <tr>
              <th scope="row">{{ t.technology }}</th>
              <td>{{ fmt(t.precision) }}</td>
              <td>{{ fmt(t.attribution) }}</td>
              <td>{{ fmt(t.withinOne) }}</td>
            </tr>
          }
        </tbody>
      </table>
      <p>{{ c.targetsStatus }}</p>
      <h3>False positives</h3>
      <ul>
        @for (f of c.falsePositives; track f.scoreId) {
          <li>{{ f.technology }}: {{ f.developer }}, {{ f.competency }}. {{ f.note }}</li>
        } @empty {
          <li>None.</li>
        }
      </ul>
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
        <fieldset>
          <legend>Adjudicated reference (optional)</legend>
          <p>
            <label for="p-ref">Reference level (0 to 10)</label>
            <input
              id="p-ref"
              type="number"
              min="0"
              max="10"
              step="0.1"
              formControlName="referenceLevel"
            />
          </p>
          <p>
            <label for="p-claim">Accepted claim valid</label>
            <select id="p-claim" formControlName="claimValid">
              <option value="">Not assessed</option>
              <option value="true">Valid</option>
              <option value="false">Not valid (false positive)</option>
            </select>
          </p>
          <p>
            <label for="p-attr">Contributor attribution correct</label>
            <select id="p-attr" formControlName="attributionCorrect">
              <option value="">Not assessed</option>
              <option value="true">Correct</option>
              <option value="false">Incorrect</option>
            </select>
          </p>
          <p>
            <label for="p-second">Second reviewer (username)</label>
            <input id="p-second" formControlName="secondReviewer" maxlength="100" />
          </p>
          <p>
            <label for="p-sme">SME adjudication of discrepancies (needs a second reviewer)</label>
            <textarea id="p-sme" formControlName="smeAdjudication" maxlength="1000"></textarea>
          </p>
        </fieldset>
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
  protected readonly canExport = computed(() => this.session.can(['EXPORT_REPORTS']));
  protected readonly ld = new Loader();
  protected readonly bins = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9];
  protected readonly methods = signal<{ id: number; name: string; status: string }[]>([]);
  protected readonly dist = signal<Distribution | null>(null);
  protected readonly results = signal<Results | null>(null);
  protected readonly cal = signal<Calibration | null>(null);
  protected readonly reviewing = signal<Result | null>(null);
  protected readonly message = signal('');
  protected readonly failure = signal('');
  protected readonly busy = signal(false);
  private method = '';
  protected readonly form = this.fb.group({
    outcome: ['AGREE'],
    correctionNote: [''],
    deviation: [''],
    referenceLevel: this.fb.control<number | null>(null),
    claimValid: [''],
    attributionCorrect: [''],
    secondReviewer: [''],
    smeAdjudication: [''],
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
    this.cal.set(null);
    void this.ld.run(() => this.refresh());
  }

  protected loadResults(page: number) {
    void this.ld.run(() => this.fetch(page));
  }

  // The reason for a missing score is in the result's explanation (UI-05), not repeated here.
  protected score(x: Result) {
    return proficiency({ ...x, insufficientReason: null });
  }

  protected scopes(c: Calibration) {
    return [c.overall, ...c.byTechnology];
  }

  protected fmt(m: Metric) {
    return m.total === 0
      ? 'No adjudicated data'
      : `${m.successes}/${m.total} = ${pct(m.rate!)} (95% CI ${pct(m.low!)} to ${pct(m.high!)}); proposed target ${pct(m.target)}`;
  }

  protected loadCalibration() {
    void this.ld.run(async () =>
      this.cal.set(await this.ld.get<Calibration>('/api/v1/pilot/calibration', this.scope())),
    );
  }

  protected exportCalibration() {
    void this.ld.run(async () => {
      const a = document.createElement('a');
      a.href = URL.createObjectURL(
        await this.ld.blob(
          `/api/v1/pilot/calibration.csv${this.method ? `?methodologyId=${this.method}` : ''}`,
        ),
      );
      a.download = 'pilot-calibration.csv';
      a.click();
      URL.revokeObjectURL(a.href);
    }, 'The export failed. Try again.');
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
      await firstValueFrom(
        this.http.post('/api/v1/pilot/reviews', {
          scoreId: x.scoreId,
          outcome: v.outcome,
          correctionNote: v.correctionNote,
          deviation: v.deviation,
          referenceLevel: v.referenceLevel,
          claimValid: tri(v.claimValid),
          attributionCorrect: tri(v.attributionCorrect),
          secondReviewer: v.secondReviewer,
          smeAdjudication: v.smeAdjudication,
        }),
      );
      this.reviewing.set(null);
      this.message.set('Review recorded.');
      await this.ld.run(() => this.fetch(this.results()!.page));
    } catch (e) {
      this.failure.set(problem(e));
    }
    this.busy.set(false);
  }
}
