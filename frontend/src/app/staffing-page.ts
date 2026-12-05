import { Component, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import {
  Advisory,
  Cell,
  cellText,
  Loader,
  LoadState,
  Page,
  Pager,
  Priority,
  RoleGaps,
} from './api';

interface Candidate {
  developerId: number;
  displayName: string;
  requested: number;
  matches: { competency: string; result: Cell }[];
}
interface Staffing {
  lowEciThreshold: number;
  candidates: Page<Candidate>;
  unknownEvidence: number;
}

// UI-08 (PR-F034, PR-F035, DRD §9.2): explainable matches, listed by name and never ranked across methodologies; a
// low current ECI is a "verify first" flag, not an exclusion. Training priorities with unknowns kept apart.
@Component({
  imports: [Advisory, LoadState, Pager, RouterLink],
  selector: 'app-staffing-page',
  template: `
    <h1>Staffing/training insights</h1>
    <app-advisory />
    <app-load-state [loader]="ld" />
    <p>
      These insights support managers; they decide nothing. Assignments remain a human decision and
      no one is excluded automatically.
    </p>
    <h2>Staffing matches</h2>
    <form (submit)="$event.preventDefault(); find(min.value)">
      <fieldset>
        <legend>Competencies</legend>
        @for (c of competencies(); track c.id) {
          <label
            ><input type="checkbox" [value]="c.id" (change)="toggle(c.id)" /> {{ c.code }}</label
          >
        }
      </fieldset>
      <label for="st-min">Minimum level (0 to 10)</label>
      <input #min id="st-min" type="number" min="0" max="10" value="5" />
      <button type="submit">Find candidates</button>
    </form>
    @if (hint()) {
      <p role="alert">Choose at least one competency.</p>
    }
    @if (matches(); as m) {
      <table>
        <caption>
          Candidates, listed by name (not ranked)
        </caption>
        <thead>
          <tr>
            <th scope="col">Developer</th>
            <th scope="col">Coverage</th>
            <th scope="col">Evidence and qualifiers</th>
          </tr>
        </thead>
        <tbody>
          @for (c of m.candidates.items; track c.developerId) {
            <tr>
              <th scope="row">{{ c.displayName }}</th>
              <td>{{ c.matches.length }} of {{ c.requested }} competencies</td>
              <td>
                <ul>
                  @for (x of c.matches; track x.competency) {
                    <li>
                      {{ x.competency }}: {{ cell(x.result, m.lowEciThreshold)
                      }}{{ x.result.lowEci ? '. Verify before a high-impact assignment.' : '' }}
                      <a routerLink="/ui-05" [queryParams]="{ scoreId: x.result.scoreId }"
                        >Evidence for {{ x.competency }}</a
                      >
                    </li>
                  }
                </ul>
              </td>
            </tr>
          } @empty {
            <tr>
              <td colspan="3">No developer reaches this level.</td>
            </tr>
          }
        </tbody>
      </table>
      <p>
        Unknown evidence: {{ m.unknownEvidence }} other developers have no sufficient evidence for
        at least one requested competency. Unknown is not a disqualification; check them before
        deciding.
      </p>
      <app-pager [page]="m.candidates" label="Candidate pages" (go)="matchPage($event)" />
    }
    <h2>Training priorities</h2>
    <p>
      <label for="st-team">Team</label>
      <select id="st-team" (change)="team($any($event.target).value)">
        <option value="">Choose a team</option>
        @for (t of teams(); track t.id) {
          <option [value]="t.id">{{ t.name }}</option>
        }
      </select>
    </p>
    @if (training(); as t) {
      <table>
        <caption>
          Evidence-backed gaps, ranked by mean gap times members below target
        </caption>
        <thead>
          <tr>
            <th scope="col">Competency</th>
            <th scope="col">Members below target</th>
            <th scope="col">Mean gap</th>
            <th scope="col">Priority</th>
            <th scope="col">Why</th>
          </tr>
        </thead>
        <tbody>
          @for (p of t.priorities; track p.competencyId) {
            <tr>
              <th scope="row">{{ p.competency }}</th>
              <td>{{ p.below }} of {{ p.targeted }}</td>
              <td>{{ p.meanGap ?? 'Not averaged: mixed methodologies or scopes' }}</td>
              <td>{{ p.priority ?? 'Not ranked: mixed methodologies or scopes' }}</td>
              <td>{{ why(p) }}</td>
            </tr>
          } @empty {
            <tr>
              <td colspan="5">No evidence-backed gaps.</td>
            </tr>
          }
        </tbody>
      </table>
      <table>
        <caption>
          Unknown: not enough evidence, not counted as gaps
        </caption>
        <thead>
          <tr>
            <th scope="col">Competency</th>
            <th scope="col">Members unknown</th>
          </tr>
        </thead>
        <tbody>
          @for (p of t.unknowns; track p.competencyId) {
            <tr>
              <th scope="row">{{ p.competency }}</th>
              <td>{{ p.unknown }} of {{ p.targeted }}</td>
            </tr>
          } @empty {
            <tr>
              <td colspan="2">None.</td>
            </tr>
          }
        </tbody>
      </table>
    }
  `,
})
export class StaffingPage {
  protected readonly ld = new Loader();
  protected readonly cell = cellText;
  protected readonly competencies = signal<{ id: number; code: string }[]>([]);
  protected readonly teams = signal<{ id: number; name: string }[]>([]);
  protected readonly matches = signal<Staffing | null>(null);
  protected readonly training = signal<RoleGaps | null>(null);
  protected readonly hint = signal(false);
  private readonly chosen = new Set<number>();
  private query!: { competencyIds: string; minLevel: string };

  constructor() {
    void this.ld.run(async () => {
      const [competencies, teams] = await Promise.all([
        this.ld.get<{ id: number; code: string }[]>('/api/v1/competencies'),
        this.ld.get<{ id: number; name: string }[]>('/api/v1/teams'),
      ]);
      this.competencies.set(competencies);
      this.teams.set(teams);
    });
  }

  protected toggle(id: number) {
    if (!this.chosen.delete(id)) this.chosen.add(id);
  }

  protected why(p: Priority) {
    const by = p.meanGap === null ? '' : ` by ${p.meanGap} on average`;
    return `${p.below} of ${p.targeted} members whose role targets ${p.competency} are below it${by}, from published evidence.`;
  }

  protected find(minLevel: string) {
    this.hint.set(this.chosen.size === 0);
    this.query = { competencyIds: [...this.chosen].join(','), minLevel };
    if (this.chosen.size) this.matchPage(0);
  }

  protected matchPage(page: number) {
    void this.ld.run(async () =>
      this.matches.set(
        await this.ld.get<Staffing>('/api/v1/staffing-insights', {
          ...this.query,
          page,
          size: 50,
        }),
      ),
    );
  }

  protected team(id: string) {
    this.training.set(null);
    // Priorities cover the whole team; one developer row is enough.
    if (id)
      void this.ld.run(async () =>
        this.training.set(
          await this.ld.get<RoleGaps>('/api/v1/role-gaps', { teamId: id, page: 0, size: 1 }),
        ),
      );
  }
}
