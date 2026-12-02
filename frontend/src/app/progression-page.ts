import { DatePipe } from '@angular/common';
import { Component, inject, signal } from '@angular/core';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { Loader, LoadState, Page, Pager, proficiency } from './api';

interface Point {
  snapshotId: number;
  runId: number;
  finalizedAt: string;
  provisional: boolean;
  scoreId: number;
  evidenceState: string;
  proficiency: number | null;
  eci: number | null;
  insufficientReason: string | null;
  methodologyId: number;
  changes: { fromScoreId: number; reason: string }[];
  methodologyBreaks: { oldMethodologyId: number; newMethodologyId: number }[];
}

// UI-06 (PR-F031, AT-12, AT-13): snapshots oldest first, change reasons and methodology boundaries.
@Component({
  imports: [LoadState, Pager, RouterLink, DatePipe],
  selector: 'app-progression-page',
  template: `
    <h1>Progression comparison</h1>
    <app-load-state [loader]="ld" />
    @if (developerId && competencyId) {
      @if (page(); as p) {
        @if (p.items.length > 1) {
          <p>Before: {{ score(p.items[0]) }}. After: {{ score(p.items[p.items.length - 1]) }}.</p>
        }
        <table>
          <caption>
            Snapshots, oldest first
          </caption>
          <thead>
            <tr>
              <th scope="col">Snapshot</th>
              <th scope="col">Proficiency</th>
              <th scope="col">ECI</th>
              <th scope="col">Status</th>
              <th scope="col">Methodology</th>
              <th scope="col">Change reason</th>
              <th scope="col">Evidence</th>
            </tr>
          </thead>
          <tbody>
            @for (x of p.items; track x.snapshotId) {
              <tr>
                <th scope="row">
                  #{{ x.snapshotId }} (run #{{ x.runId }},
                  {{ x.finalizedAt | date: 'yyyy-MM-dd' : 'UTC' }})
                </th>
                <td>{{ score(x) }}</td>
                <td>{{ x.eci ?? 'n/a' }}</td>
                <td>{{ x.provisional ? 'Provisional' : 'Final' }}</td>
                <td>
                  #{{ x.methodologyId }}
                  @for (b of x.methodologyBreaks; track b.oldMethodologyId) {
                    <strong
                      >Methodology boundary: #{{ b.oldMethodologyId }} to #{{ b.newMethodologyId }},
                      not directly comparable</strong
                    >
                  }
                </td>
                <td>
                  @for (c of x.changes; track c.fromScoreId) {
                    {{ c.reason }}
                  } @empty {
                    None recorded
                  }
                </td>
                <td>
                  <a routerLink="/ui-05" [queryParams]="{ scoreId: x.scoreId }"
                    >Evidence for snapshot #{{ x.snapshotId }}</a
                  >
                </td>
              </tr>
            } @empty {
              <tr>
                <td colspan="7">No snapshots for this competency.</td>
              </tr>
            }
          </tbody>
        </table>
        <app-pager [page]="p" label="Snapshot pages" (go)="load($event)" />
      }
    } @else {
      <p>Open progression from a <a routerLink="/ui-03">developer's</a> skill profile.</p>
    }
  `,
})
export class ProgressionPage {
  protected readonly ld = new Loader();
  private readonly query = inject(ActivatedRoute).snapshot.queryParamMap;
  protected readonly developerId = this.query.get('developerId');
  protected readonly competencyId = this.query.get('competencyId');
  protected readonly score = proficiency;
  protected readonly page = signal<Page<Point> | null>(null);

  constructor() {
    if (this.developerId && this.competencyId) this.load(0);
  }

  protected load(page: number) {
    void this.ld.run(async () =>
      this.page.set(
        await this.ld.get<Page<Point>>(`/api/v1/developers/${this.developerId}/progression`, {
          competencyId: this.competencyId!,
          page,
          size: 20,
        }),
      ),
    );
  }
}
