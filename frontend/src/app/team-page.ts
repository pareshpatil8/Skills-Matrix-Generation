import { Component, signal } from '@angular/core';
import { Cell, cellBasis, cellText, Gap, Loader, LoadState, Page, Pager, RoleGaps } from './api';

interface Column {
  competencyId: number;
  code: string;
  denominator: number;
  scored: number;
  missingEvidence: number;
  lowEci: number;
  mixed: boolean;
  mean: number | null;
}
interface Heatmap {
  asOf: string;
  lowEciThreshold: number;
  competencies: Column[];
  developers: Page<{
    developerId: number;
    displayName: string;
    roleCode: string | null;
    cells: Cell[];
  }>;
}

// UI-07 (PR-F033, PR-F034, DRD §9.3): heatmap with denominator, missing-evidence and low-ECI cohorts kept apart, and
// role gaps where insufficient evidence is unknown, never a gap.
@Component({
  imports: [LoadState, Pager],
  selector: 'app-team-page',
  template: `
    <h1>Team &amp; project intelligence</h1>
    <app-load-state [loader]="ld" />
    <p>
      <label for="ti-team">Team</label>
      <select id="ti-team" (change)="choose($any($event.target).value)">
        <option value="">Choose a team</option>
        @for (t of teams(); track t.id) {
          <option [value]="t.id">{{ t.name }}</option>
        }
      </select>
    </p>
    @if (heat(); as h) {
      <h2>Competency heatmap</h2>
      <p>
        Current members on {{ h.asOf }}. ■ scored, ▨ scored with low current ECI (below
        {{ h.lowEciThreshold }}; verify), □ no score (insufficient or missing evidence). Means only
        cover results of one methodology and scope.
      </p>
      <table>
        <caption>
          Heatmap: developers by competency
        </caption>
        <thead>
          <tr>
            <th scope="col">Developer</th>
            @for (c of h.competencies; track c.competencyId) {
              <th scope="col">{{ c.code }}</th>
            }
          </tr>
        </thead>
        <tbody>
          @for (r of h.developers.items; track r.developerId) {
            <tr>
              <th scope="row">{{ r.displayName }} ({{ r.roleCode ?? 'no role' }})</th>
              @for (x of r.cells; track x.competencyId) {
                <td>{{ cell(x, h.lowEciThreshold) }}</td>
              }
            </tr>
          } @empty {
            <tr>
              <td [attr.colspan]="h.competencies.length + 1">No current members.</td>
            </tr>
          }
        </tbody>
        <tfoot>
          <tr>
            <th scope="row">Scored of members</th>
            @for (c of h.competencies; track c.competencyId) {
              <td>{{ c.scored }} of {{ c.denominator }}</td>
            }
          </tr>
          <tr>
            <th scope="row">No score or missing evidence</th>
            @for (c of h.competencies; track c.competencyId) {
              <td>{{ c.missingEvidence }}</td>
            }
          </tr>
          <tr>
            <th scope="row">Low-ECI cohort (ECI &lt; {{ h.lowEciThreshold }})</th>
            @for (c of h.competencies; track c.competencyId) {
              <td>{{ c.lowEci }}</td>
            }
          </tr>
          <tr>
            <th scope="row">Mean of scored</th>
            @for (c of h.competencies; track c.competencyId) {
              <td>{{ mean(c) }}</td>
            }
          </tr>
        </tfoot>
      </table>
      <app-pager [page]="h.developers" label="Heatmap pages" (go)="heatPage($event)" />
    }
    @if (gaps(); as g) {
      <h2>Role gaps</h2>
      <p>
        Target minus demonstrated score for each developer's current role. Without sufficient
        evidence the gap is unknown: missing commits do not prove a missing skill.
      </p>
      <table>
        <caption>
          Role gaps
        </caption>
        <thead>
          <tr>
            <th scope="col">Developer</th>
            <th scope="col">Role</th>
            <th scope="col">Competency</th>
            <th scope="col">Target</th>
            <th scope="col">Demonstrated</th>
            <th scope="col">Gap</th>
            <th scope="col">Basis</th>
          </tr>
        </thead>
        <tbody>
          @for (d of g.developers.items; track d.developerId) {
            @for (x of d.gaps; track x.competencyId) {
              <tr>
                <th scope="row">{{ d.displayName }}</th>
                <td>{{ d.roleCode }}</td>
                <td>{{ x.competency }}</td>
                <td>{{ x.target }}/10</td>
                <td>{{ cell(x.result, g.lowEciThreshold) }}</td>
                <td>{{ gap(x) }}</td>
                <td>{{ basis(x.result) }}</td>
              </tr>
            } @empty {
              <tr>
                <th scope="row">{{ d.displayName }}</th>
                <td colspan="6">
                  {{ d.roleCode ? 'No targets for ' + d.roleCode : 'No role assigned: no targets' }}
                </td>
              </tr>
            }
          } @empty {
            <tr>
              <td colspan="7">No current members.</td>
            </tr>
          }
        </tbody>
      </table>
      <app-pager [page]="g.developers" label="Role gap pages" (go)="gapPage($event)" />
    }
  `,
})
export class TeamPage {
  protected readonly ld = new Loader();
  protected readonly cell = cellText;
  protected readonly basis = cellBasis;
  protected readonly teams = signal<{ id: number; name: string }[]>([]);
  protected readonly heat = signal<Heatmap | null>(null);
  protected readonly gaps = signal<RoleGaps | null>(null);
  private team!: string;

  constructor() {
    void this.ld.run(async () =>
      this.teams.set(await this.ld.get<{ id: number; name: string }[]>('/api/v1/teams')),
    );
  }

  protected mean(c: Column) {
    return c.mixed
      ? 'Not averaged: mixed methodologies or scopes'
      : c.mean === null
        ? 'n/a'
        : `${c.mean}/10`;
  }

  protected gap(x: Gap) {
    return x.status === 'UNKNOWN'
      ? 'Unknown: not enough evidence (not a gap)'
      : x.status === 'GAP'
        ? `${x.gap} below target`
        : 'Target met';
  }

  protected choose(id: string) {
    this.team = id;
    this.heat.set(null);
    this.gaps.set(null);
    if (id)
      void this.ld.run(async () => {
        await Promise.all([this.fetchHeat(0), this.fetchGaps(0)]);
      });
  }

  protected heatPage(page: number) {
    void this.ld.run(() => this.fetchHeat(page));
  }

  protected gapPage(page: number) {
    void this.ld.run(() => this.fetchGaps(page));
  }

  private async fetchHeat(page: number) {
    this.heat.set(
      await this.ld.get<Heatmap>(`/api/v1/teams/${this.team}/heatmap`, { page, size: 50 }),
    );
  }

  private async fetchGaps(page: number) {
    this.gaps.set(
      await this.ld.get<RoleGaps>('/api/v1/role-gaps', { teamId: this.team, page, size: 50 }),
    );
  }
}
