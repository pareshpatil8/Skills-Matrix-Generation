import { DatePipe } from '@angular/common';
import { Component, inject, signal } from '@angular/core';
import { FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { SessionService } from './session';
import { Advisory, Loader, LoadState, Page, Pager, proficiency } from './api';

interface Explanation {
  competency: string;
  scopeKey: string;
  asOf: string;
  evidenceState: string;
  proficiency: number | null;
  insufficientReason: string | null;
  eci: number | null;
  eciBreakdown: {
    dimension: string;
    observedValue: number;
    weight: number;
    capReason: string | null;
  }[];
  methodology: { name: string; status: string; experimental: boolean };
  level: { technology: string; level: number; label: string; interpretation: string } | null;
}
interface Item {
  observationId: number;
  claimType: string;
  validation: { outcome: string; validatorVersion: string };
  attribution: { developerId: number; role: string; confidence: number };
  references: {
    system: string;
    projectRef: string;
    objectExternalId: string;
    revision: number;
    path: string;
    lineFrom: number;
    lineTo: number;
    sourceAvailable: boolean;
  }[];
  contributions: { indicator: string; amount: number }[];
}
interface Dispute {
  id: number;
  openedBy: string;
  reason: string;
  evidenceRefs: string | null;
  status: string;
  resolvedBy: string | null;
  resolution: string | null;
}
interface Rating {
  id: number;
  rater: string;
  kind: string;
  rating: number;
  state: string;
  rationale: string;
}

// UI-05: provenance, references, observations, attribution and validation; human ratings optional (AT-14).
@Component({
  imports: [Advisory, LoadState, Pager, RouterLink, DatePipe, ReactiveFormsModule],
  selector: 'app-evidence-page',
  template: `
    <h1>Evidence explorer</h1>
    <app-advisory />
    <app-load-state [loader]="ld" />
    @if (scoreId) {
      @if (exp(); as x) {
        <h2>{{ x.competency }}</h2>
        <dl>
          <dt>Proficiency</dt>
          <dd>{{ score(x) }}</dd>
          <dt>ECI</dt>
          <dd>{{ x.eci ?? 'n/a' }}</dd>
          <dt>Scope</dt>
          <dd>{{ x.scopeKey }}</dd>
          <dt>Assessed (UTC)</dt>
          <dd>{{ x.asOf | date: 'yyyy-MM-dd HH:mm' : 'UTC' }}</dd>
          <dt>Methodology</dt>
          <dd>
            {{ x.methodology.name }} ({{ x.methodology.status
            }}{{ x.methodology.experimental ? ', Experimental' : '' }})
          </dd>
          <dt>Level descriptor</dt>
          <dd>
            @if (x.level; as l) {
              Level {{ l.level }} {{ l.label
              }}{{ l.technology === '*' ? '' : ' (' + l.technology + ')' }}: {{ l.interpretation
              }}{{ x.methodology.experimental ? ' (Experimental)' : '' }}
            } @else {
              n/a
            }
          </dd>
        </dl>
        <table>
          <caption>
            ECI breakdown (recency lowers ECI only, never proficiency)
          </caption>
          <thead>
            <tr>
              <th scope="col">Dimension</th>
              <th scope="col">Observed</th>
              <th scope="col">Weight</th>
              <th scope="col">Cap</th>
            </tr>
          </thead>
          <tbody>
            @for (e of x.eciBreakdown; track e.dimension) {
              <tr>
                <th scope="row">{{ e.dimension }}</th>
                <td>{{ e.observedValue }}</td>
                <td>{{ e.weight }}</td>
                <td>{{ e.capReason ?? 'none' }}</td>
              </tr>
            } @empty {
              <tr>
                <td colspan="4">No ECI breakdown.</td>
              </tr>
            }
          </tbody>
        </table>
      }
      @if (ev(); as p) {
        <table>
          <caption>
            Observations ({{
              p.total
            }})
          </caption>
          <thead>
            <tr>
              <th scope="col">Observation</th>
              <th scope="col">Validation</th>
              <th scope="col">Contributor</th>
              <th scope="col">Source references</th>
              <th scope="col">Contributions</th>
            </tr>
          </thead>
          <tbody>
            @for (i of p.items; track i.observationId) {
              <tr>
                <th scope="row">#{{ i.observationId }} {{ i.claimType }}</th>
                <td>{{ i.validation.outcome }} (validator {{ i.validation.validatorVersion }})</td>
                <td>
                  Developer #{{ i.attribution.developerId }}, {{ i.attribution.role }}, confidence
                  {{ i.attribution.confidence }}
                </td>
                <td>
                  <ul>
                    @for (r of i.references; track $index) {
                      <li>
                        {{ r.system }} {{ r.projectRef }} {{ r.objectExternalId }} rev
                        {{ r.revision }}: {{ r.path }} lines {{ r.lineFrom }}-{{ r.lineTo
                        }}{{ r.sourceAvailable ? '' : ' (source no longer available)' }}
                      </li>
                    }
                  </ul>
                </td>
                <td>
                  @for (c of i.contributions; track c.indicator) {
                    {{ c.indicator }} {{ c.amount }}
                  }
                </td>
              </tr>
            } @empty {
              <tr>
                <td colspan="5">No observations.</td>
              </tr>
            }
          </tbody>
        </table>
        <app-pager [page]="p" label="Observation pages" (go)="load($event)" />
      }
      @if (ratings(); as rs) {
        @if (rs.length) {
          <table>
            <caption>
              Human ratings
            </caption>
            <thead>
              <tr>
                <th scope="col">Rater</th>
                <th scope="col">Kind</th>
                <th scope="col">Rating</th>
                <th scope="col">State</th>
                <th scope="col">Rationale</th>
              </tr>
            </thead>
            <tbody>
              @for (r of rs; track r.id) {
                <tr>
                  <th scope="row">{{ r.rater }}</th>
                  <td>{{ r.kind }}</td>
                  <td>{{ r.rating }}</td>
                  <td>{{ r.state }}</td>
                  <td>{{ r.rationale }}</td>
                </tr>
              }
            </tbody>
          </table>
        } @else {
          <p>No human ratings recorded. The automated advisory result stands without them.</p>
        }
      }
      @if (disputes(); as ds) {
        @if (ds.length) {
          <table>
            <caption>
              Disputes (the score changes only through a new run or methodology)
            </caption>
            <thead>
              <tr>
                <th scope="col">Opened by</th>
                <th scope="col">Reason</th>
                <th scope="col">Evidence references</th>
                <th scope="col">Status</th>
                <th scope="col">Resolution</th>
              </tr>
            </thead>
            <tbody>
              @for (d of ds; track d.id) {
                <tr>
                  <th scope="row">{{ d.openedBy }}</th>
                  <td>{{ d.reason }}</td>
                  <td>{{ d.evidenceRefs ?? 'none' }}</td>
                  <td>{{ d.status }}</td>
                  <td>
                    {{ d.resolution ? d.resolvedBy + ': ' + d.resolution : 'open' }}
                    @if (d.status === 'OPEN' && canResolve) {
                      <button
                        type="button"
                        [attr.aria-label]="'Resolve dispute #' + d.id"
                        (click)="startResolve(d)"
                      >
                        Resolve
                      </button>
                    }
                  </td>
                </tr>
              }
            </tbody>
          </table>
        } @else {
          <p>No disputes recorded.</p>
        }
      }
      @if (resolving(); as d) {
        <form
          [formGroup]="resolveForm"
          (ngSubmit)="resolve(d)"
          novalidate
          aria-labelledby="e-res-title"
        >
          <h3 id="e-res-title">Resolve dispute #{{ d.id }}</h3>
          <p>
            <label for="e-outcome">Outcome</label>
            <select id="e-outcome" formControlName="outcome">
              <option value="ACCEPTED">Accepted</option>
              <option value="REJECTED">Rejected</option>
            </select>
          </p>
          <p>
            <label for="e-rationale">Resolution note (required)</label>
            <textarea
              id="e-rationale"
              formControlName="rationale"
              maxlength="2000"
              [attr.aria-invalid]="
                resolveForm.controls.rationale.touched && resolveForm.controls.rationale.invalid
              "
            ></textarea>
          </p>
          @if (resolveForm.controls.rationale.touched && resolveForm.controls.rationale.invalid) {
            <p role="alert">A resolution note is required.</p>
          }
          <button type="submit">Resolve dispute</button>
          <button type="button" (click)="resolving.set(null)">Cancel</button>
        </form>
      }
      @if (canRaise) {
        <form
          [formGroup]="raiseForm"
          (ngSubmit)="raise()"
          novalidate
          aria-labelledby="e-raise-title"
        >
          <h3 id="e-raise-title">Raise dispute</h3>
          <p>
            <label for="e-reason">Reason (required)</label>
            <textarea
              id="e-reason"
              formControlName="reason"
              maxlength="2000"
              [attr.aria-invalid]="
                raiseForm.controls.reason.touched && raiseForm.controls.reason.invalid
              "
            ></textarea>
          </p>
          @if (raiseForm.controls.reason.touched && raiseForm.controls.reason.invalid) {
            <p role="alert">A reason is required.</p>
          }
          <p>
            <label for="e-refs">Evidence references (optional)</label>
            <input id="e-refs" formControlName="evidenceRefs" maxlength="1000" />
          </p>
          <button type="submit">Raise dispute</button>
        </form>
      }
    } @else {
      <p>Open evidence from a <a routerLink="/ui-03">developer's</a> skill profile.</p>
    }
  `,
})
export class EvidencePage {
  protected readonly ld = new Loader();
  protected readonly scoreId = inject(ActivatedRoute).snapshot.queryParamMap.get('scoreId');
  protected readonly score = proficiency;
  protected readonly exp = signal<Explanation | null>(null);
  protected readonly ev = signal<Page<Item> | null>(null);
  protected readonly ratings = signal<Rating[] | null>(null);
  protected readonly disputes = signal<Dispute[] | null>(null);
  protected readonly resolving = signal<Dispute | null>(null);
  private readonly session = inject(SessionService);
  protected readonly canRaise = this.session.can(['RATE_RESULTS']);
  protected readonly canResolve = this.session.can(['APPROVE_OFFICIAL_RATING']);
  private readonly fb = inject(FormBuilder).nonNullable;
  protected readonly raiseForm = this.fb.group({
    reason: ['', Validators.required],
    evidenceRefs: '',
  });
  protected readonly resolveForm = this.fb.group({
    outcome: 'ACCEPTED',
    rationale: ['', Validators.required],
  });

  constructor() {
    if (this.scoreId)
      void this.ld.run(async () => {
        const base = `/api/v1/competency-results/${this.scoreId}`;
        const [exp, ratings, disputes] = await Promise.all([
          this.ld.get<Explanation>(`${base}/explanation`),
          this.ld.get<Rating[]>(`${base}/ratings`),
          this.ld.get<Dispute[]>(`${base}/disputes`),
        ]);
        this.exp.set(exp);
        this.ratings.set(ratings);
        this.disputes.set(disputes);
        await this.fetch(0);
      });
  }

  protected startResolve(d: Dispute) {
    this.resolveForm.reset();
    this.resolving.set(d);
  }

  // 400/403/409 reasons from the API surface through the load-state alert.
  protected async raise() {
    this.raiseForm.markAllAsTouched();
    if (this.raiseForm.invalid) return;
    const { reason, evidenceRefs } = this.raiseForm.getRawValue();
    await this.submit(`/api/v1/competency-results/${this.scoreId}/disputes`, {
      reason,
      evidenceRefs: evidenceRefs || null,
    });
    if (!this.ld.error()) this.raiseForm.reset();
  }

  protected async resolve(d: Dispute) {
    this.resolveForm.markAllAsTouched();
    if (this.resolveForm.invalid) return;
    await this.submit(`/api/v1/disputes/${d.id}/resolve`, this.resolveForm.getRawValue());
    if (!this.ld.error()) this.resolving.set(null);
  }

  private submit(url: string, body: object) {
    return this.ld.run(
      async () => {
        await this.ld.write('POST', url, body);
        this.disputes.set(
          await this.ld.get<Dispute[]>(`/api/v1/competency-results/${this.scoreId}/disputes`),
        );
      },
      'Could not save the dispute. Try again.',
      true,
    );
  }

  protected load(page: number) {
    void this.ld.run(() => this.fetch(page));
  }

  private async fetch(page: number) {
    this.ev.set(
      await this.ld.get<Page<Item>>(`/api/v1/competency-results/${this.scoreId}/evidence`, {
        page,
        size: 20,
      }),
    );
  }
}
