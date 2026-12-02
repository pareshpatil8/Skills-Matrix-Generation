import { Component, computed, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import { Loader, LoadState } from './api';

interface Developer {
  id: number;
  gitlabUserId: number;
  username: string;
  displayName: string;
  status: string;
  mergedIntoId: number | null;
}
interface Team {
  id: number;
  name: string;
}

// UI-03: search by name, filter by team (current members), today's role, identity mapping status (PR-F046).
@Component({
  imports: [LoadState, RouterLink],
  selector: 'app-directory-page',
  template: `
    <h1>Developer directory</h1>
    <app-load-state [loader]="ld" />
    @if (summary(); as s) {
      <p>
        Identity coverage: {{ s.unattributableContributions }} contributions not attributed to a
        developer, {{ s.unverifiedAliases }} aliases awaiting verification.
      </p>
    }
    <p>
      <label for="dir-q">Search by name</label>
      <input id="dir-q" type="search" (input)="q.set($any($event.target).value)" />
      <label for="dir-team">Team</label>
      <select id="dir-team" (change)="team($any($event.target).value)">
        <option value="">All teams</option>
        @for (t of teams(); track t.id) {
          <option [value]="t.id">{{ t.name }}</option>
        }
      </select>
    </p>
    <table>
      <caption>
        Developers ({{
          rows().length
        }})
      </caption>
      <thead>
        <tr>
          <th scope="col">Name</th>
          <th scope="col">Username</th>
          <th scope="col">GitLab user</th>
          <th scope="col">Role</th>
          <th scope="col">Identity mapping</th>
        </tr>
      </thead>
      <tbody>
        @for (d of rows(); track d.id) {
          <tr>
            <th scope="row">
              <a routerLink="/ui-04" [queryParams]="{ developerId: d.id }">{{ d.displayName }}</a>
            </th>
            <td>{{ d.username }}</td>
            <td>{{ d.gitlabUserId }}</td>
            <td>{{ roles().get(d.id) ?? 'No role assigned' }}</td>
            <td>
              {{ d.status }}{{ d.mergedIntoId === null ? '' : ': merged into #' + d.mergedIntoId }}
            </td>
          </tr>
        } @empty {
          <tr>
            <td colspan="5">No developers match.</td>
          </tr>
        }
      </tbody>
    </table>
  `,
})
export class DirectoryPage {
  protected readonly ld = new Loader();
  protected readonly q = signal('');
  private readonly developers = signal<Developer[]>([]);
  private readonly members = signal<Set<number> | null>(null);
  protected readonly teams = signal<Team[]>([]);
  protected readonly roles = signal(new Map<number, string>());
  protected readonly summary = signal<{
    unattributableContributions: number;
    unverifiedAliases: number;
  } | null>(null);
  protected readonly rows = computed(() => {
    const q = this.q().trim().toLowerCase();
    const m = this.members();
    return this.developers().filter(
      (d) =>
        (m === null || m.has(d.id)) &&
        [d.displayName, d.username].some((s) => s.toLowerCase().includes(q)),
    );
  });

  constructor() {
    void this.ld.run(async () => {
      const [devs, teams, summary, roles] = await Promise.all([
        this.ld.get<Developer[]>('/api/v1/identity/developers'),
        this.ld.get<Team[]>('/api/v1/teams'),
        this.ld.get<{ unattributableContributions: number; unverifiedAliases: number }>(
          '/api/v1/identity/coverage',
        ),
        this.ld.get<{ developerId: number; roleCode: string }[]>('/api/v1/developer-roles'),
      ]);
      this.roles.set(new Map(roles.map((r) => [r.developerId, r.roleCode])));
      this.developers.set(devs);
      this.teams.set(teams);
      this.summary.set(summary);
    });
  }

  protected team(id: string) {
    this.members.set(null);
    if (id)
      void this.ld.run(async () => {
        const m = await this.ld.get<{ developerId: number }[]>(`/api/v1/teams/${id}/members`);
        this.members.set(new Set(m.map((x) => x.developerId)));
      });
  }
}
