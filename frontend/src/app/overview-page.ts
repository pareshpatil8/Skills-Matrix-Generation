import { DatePipe } from '@angular/common';
import { Component, signal } from '@angular/core';
import { coverage, Loader, LoadState, Page, Pager, RunCoverage, runLabel } from './api';

interface Run {
  id: number;
  runType: string;
  scopeKey: string;
  executionState: string;
  publicationState: string;
}
interface Snapshot {
  id: number;
  runId: number;
  methodologyId: number;
  sourceCutoff: string;
  coverage: RunCoverage;
  finalizedAt: string;
}
interface Status {
  paused: boolean;
  tasks: Record<string, number>;
}
interface Overview {
  developers: number;
  teams: number;
  unattributable: number;
  unverified: number;
  latest: [Run, Status] | null;
}

// UI-02 (PR-F034, PR-F046, AT-15).
@Component({
  imports: [LoadState, Pager, DatePipe],
  selector: 'app-overview-page',
  template: `
    <h1>Management overview</h1>
    <app-load-state [loader]="ld" />
    @if (data(); as d) {
      <h2>Scope and coverage</h2>
      <dl>
        <dt>Developers</dt>
        <dd>{{ d.developers }}</dd>
        <dt>Teams</dt>
        <dd>{{ d.teams }}</dd>
        <dt>Contributions not attributed to a developer</dt>
        <dd>{{ d.unattributable }}</dd>
        <dt>Identity aliases awaiting verification</dt>
        <dd>{{ d.unverified }}</dd>
      </dl>
      <h2>Latest run</h2>
      @if (d.latest; as l) {
        @let r = l[0];
        <dl>
          <dt>Run</dt>
          <dd>#{{ r.id }} {{ r.runType }}, scope {{ r.scopeKey }}</dd>
          <dt>Status</dt>
          <dd>
            <strong>{{ label(r.publicationState) }}</strong>
          </dd>
          <dt>Execution</dt>
          <dd>{{ r.executionState }}{{ l[1].paused ? ' (paused)' : '' }}</dd>
          <dt>Publication</dt>
          <dd>{{ r.publicationState }}</dd>
          <dt>Tasks</dt>
          <dd>{{ tasks(l[1]) }}</dd>
        </dl>
      } @else {
        <p>No assessment run yet.</p>
      }
    }
    @if (snapshots(); as s) {
      <table>
        <caption>
          Latest snapshots
        </caption>
        <thead>
          <tr>
            <th scope="col">Snapshot</th>
            <th scope="col">Run</th>
            <th scope="col">Finalized (UTC)</th>
            <th scope="col">Source cutoff (UTC)</th>
            <th scope="col">Methodology</th>
            <th scope="col">Coverage</th>
          </tr>
        </thead>
        <tbody>
          @for (n of s.items; track n.id) {
            <tr>
              <th scope="row">#{{ n.id }}</th>
              <td>#{{ n.runId }}</td>
              <td>{{ n.finalizedAt | date: 'yyyy-MM-dd HH:mm' : 'UTC' }}</td>
              <td>{{ n.sourceCutoff | date: 'yyyy-MM-dd HH:mm' : 'UTC' }}</td>
              <td>#{{ n.methodologyId }}</td>
              <td>{{ cov(n.coverage) }}</td>
            </tr>
          } @empty {
            <tr>
              <td colspan="6">No snapshots yet.</td>
            </tr>
          }
        </tbody>
      </table>
      <app-pager [page]="s" label="Snapshot pages" (go)="loadSnapshots($event)" />
    }
  `,
})
export class OverviewPage {
  protected readonly ld = new Loader();
  protected readonly label = runLabel;
  protected readonly cov = coverage;
  protected readonly data = signal<Overview | null>(null);
  protected readonly snapshots = signal<Page<Snapshot> | null>(null);

  constructor() {
    void this.ld.run(async () => {
      const [devs, teams, cov, runs] = await Promise.all([
        this.ld.get<unknown[]>('/api/v1/identity/developers'),
        this.ld.get<unknown[]>('/api/v1/teams'),
        this.ld.get<{ unattributableContributions: number; unverifiedAliases: number }>(
          '/api/v1/identity/coverage',
        ),
        this.ld.get<Page<Run>>('/api/v1/assessment-runs', { size: 1 }),
      ]);
      const latest = runs.items[0];
      // The detail read re-derives the execution state; the list holds the last derived one.
      this.data.set({
        developers: devs.length,
        teams: teams.length,
        unattributable: cov.unattributableContributions,
        unverified: cov.unverifiedAliases,
        latest: latest
          ? await Promise.all([
              this.ld.get<Run>(`/api/v1/assessment-runs/${latest.id}`),
              this.ld.get<Status>(`/api/v1/runs/${latest.id}/status`),
            ])
          : null,
      });
      this.snapshots.set(
        await this.ld.get<Page<Snapshot>>('/api/v1/snapshots', { page: 0, size: 10 }),
      );
    });
  }

  protected tasks(s: Status) {
    return (
      Object.entries(s.tasks)
        .map(([k, v]) => `${k} ${v}`)
        .join(', ') || 'none'
    );
  }

  protected loadSnapshots(page: number) {
    void this.ld.run(async () =>
      this.snapshots.set(
        await this.ld.get<Page<Snapshot>>('/api/v1/snapshots', { page, size: 10 }),
      ),
    );
  }
}
