import { DatePipe } from '@angular/common';
import { Component, inject, signal } from '@angular/core';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import {
  Advisory,
  coverage,
  Loader,
  LoadState,
  Page,
  Pager,
  proficiency,
  RunCoverage,
} from './api';

interface Current {
  result: {
    scoreId: number;
    competencyId: number;
    competency: string;
    evidenceState: string;
    proficiency: number | null;
    eci: number | null;
    insufficientReason: string | null;
    experimental: boolean;
    asOf: string;
  };
  runId: number;
  provisional: boolean;
  coverage: RunCoverage;
  sourceWatermark: string | null;
}
interface Coverage {
  identities: { username: string; status: string }[];
  sourcesSeen: string[];
  coverageGaps: string[];
  creditedContributions: number;
  pendingContributions: number;
}
interface Target {
  roleCode: string;
  competencyCode: string;
  targetLevel: number;
}

// PR-F050: management filters, kept in the URL so a filtered view can be shared and reloaded.
const FILTERS = [
  { key: 'technologyId', label: 'Technology ID', type: 'number' },
  { key: 'competencyId', label: 'Competency ID', type: 'number' },
  { key: 'projectId', label: 'Project ID', type: 'number' },
  { key: 'teamId', label: 'Team ID', type: 'number' },
  { key: 'asOfFrom', label: 'Assessed from', type: 'date' },
  { key: 'asOfTo', label: 'Assessed to', type: 'date' },
  { key: 'eciMin', label: 'ECI at least', type: 'number' },
  { key: 'eciMax', label: 'ECI at most', type: 'number' },
];

// UI-04 (AT-09, AT-11, DRD 491): proficiency and ECI/recency are separate columns; no score is never 0/10.
@Component({
  imports: [Advisory, LoadState, Pager, RouterLink, DatePipe],
  selector: 'app-profile-page',
  template: `
    <h1>Developer skill profile</h1>
    <app-advisory />
    <app-load-state [loader]="ld" />
    @if (developerId) {
      @if (cov(); as c) {
        <h2>Identity and source coverage</h2>
        <dl>
          <dt>Role</dt>
          <dd>{{ role ?? 'No role assigned' }}</dd>
          <dt>Identities</dt>
          <dd>
            @for (i of c.identities; track i.username) {
              {{ i.username }} ({{ i.status }})
            }
          </dd>
          <dt>Sources seen</dt>
          <dd>{{ c.sourcesSeen.join(', ') || 'none' }}</dd>
          <dt>Coverage gaps</dt>
          <dd>{{ c.coverageGaps.join(', ') || 'none' }}</dd>
          <dt>Contributions</dt>
          <dd>
            {{ c.creditedContributions }} credited, {{ c.pendingContributions }} pending alias
            verification
          </dd>
        </dl>
      }
      <form (submit)="apply($event)" aria-label="Profile filters">
        @for (f of filters; track f.key) {
          <label [for]="'pf-' + f.key">{{ f.label }}</label>
          <input
            [id]="'pf-' + f.key"
            [name]="f.key"
            [type]="f.type"
            min="0"
            [value]="params[f.key] ?? ''"
          />
        }
        <button type="submit">Apply filters</button>
      </form>
      @if (page(); as p) {
        <table>
          <caption>
            Competencies
          </caption>
          <thead>
            <tr>
              <th scope="col">Competency</th>
              <th scope="col">Proficiency</th>
              <th scope="col">ECI</th>
              <th scope="col">Recency</th>
              <th scope="col">Role target</th>
              <th scope="col">Scope and coverage</th>
              <th scope="col">Labels</th>
              <th scope="col">Details</th>
            </tr>
          </thead>
          <tbody>
            @for (c of p.items; track c.result.scoreId) {
              <tr>
                <th scope="row">{{ c.result.competency }}</th>
                <td>{{ score(c.result) }}</td>
                <td>{{ c.result.eci ?? 'n/a' }}</td>
                <td>
                  Assessed {{ c.result.asOf | date: 'yyyy-MM-dd' : 'UTC' }}; source data to
                  {{ (c.sourceWatermark | date: 'yyyy-MM-dd' : 'UTC') ?? 'unknown' }}
                </td>
                <td>{{ targets(c.result.competency) }}</td>
                <td>Run #{{ c.runId }}: {{ covText(c.coverage) }}</td>
                <td>
                  {{ c.provisional ? 'Provisional' : 'Final'
                  }}{{ c.result.experimental ? ', Experimental' : '' }}
                </td>
                <td>
                  <a routerLink="/ui-05" [queryParams]="{ scoreId: c.result.scoreId }"
                    >Evidence for {{ c.result.competency }}</a
                  >
                  <a
                    routerLink="/ui-06"
                    [queryParams]="{ developerId, competencyId: c.result.competencyId }"
                    >Progression of {{ c.result.competency }}</a
                  >
                </td>
              </tr>
            } @empty {
              <tr>
                <td colspan="8">No published results for this developer.</td>
              </tr>
            }
          </tbody>
        </table>
        <app-pager [page]="p" label="Competency pages" (go)="load($event)" />
      }
    } @else {
      <p>Choose a developer in the <a routerLink="/ui-03">developer directory</a>.</p>
    }
  `,
})
export class ProfilePage {
  protected readonly ld = new Loader();
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);
  protected readonly developerId = this.route.snapshot.queryParamMap.get('developerId');
  protected readonly filters = FILTERS;
  protected params: Record<string, string> = Object.fromEntries(
    FILTERS.flatMap((f) => {
      const v = this.route.snapshot.queryParamMap.get(f.key);
      return v ? [[f.key, v]] : [];
    }),
  );
  protected readonly score = proficiency;
  protected readonly covText = coverage;
  protected readonly page = signal<Page<Current> | null>(null);
  protected readonly cov = signal<Coverage | null>(null);
  private roleTargets: Target[] | undefined;
  protected role: string | undefined;

  constructor() {
    if (this.developerId)
      void this.ld.run(async () => {
        const [cov, targets, roles] = await Promise.all([
          this.ld.get<Coverage>(`/api/v1/identity/developers/${this.developerId}/coverage`),
          // No ACTIVE taxonomy is a valid state: targets are then shown as unavailable.
          this.ld.get<{ model: { roleTargets: Target[] } }>('/api/v1/taxonomy/active').then(
            (t) => t.model.roleTargets,
            () => undefined,
          ),
          this.ld.get<{ roleCode: string }[]>('/api/v1/developer-roles', {
            developerId: this.developerId!,
          }),
        ]);
        this.role = roles[0]?.roleCode;
        this.cov.set(cov);
        this.roleTargets = targets;
        await this.fetch(0);
      });
  }

  // Only the developer's current role's target applies (PR-F033).
  protected targets(code: string) {
    if (this.roleTargets === undefined) return 'unavailable';
    if (this.role === undefined) return 'No role assigned';
    const t = this.roleTargets.find((t) => t.roleCode === this.role && t.competencyCode === code);
    return t ? `${t.targetLevel}/10 (${t.roleCode})` : `none for ${this.role}`;
  }

  protected apply(e: Event) {
    e.preventDefault();
    const data = new FormData(e.target as HTMLFormElement);
    this.params = Object.fromEntries(
      FILTERS.flatMap((f) => {
        const v = data.get(f.key) as string;
        return v ? [[f.key, v]] : [];
      }),
    );
    void this.router.navigate([], {
      queryParams: { developerId: this.developerId, ...this.params },
    });
    this.load(0);
  }

  protected load(page: number) {
    void this.ld.run(() => this.fetch(page));
  }

  private async fetch(page: number) {
    this.page.set(
      await this.ld.get<Page<Current>>('/api/v1/profiles/current', {
        developerId: this.developerId!,
        ...this.params,
        page,
        size: 50,
      }),
    );
  }
}
