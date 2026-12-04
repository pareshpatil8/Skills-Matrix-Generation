import { DatePipe } from '@angular/common';
import { Component, inject, signal } from '@angular/core';
import { FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { Loader, LoadState, Page, Pager } from './api';
import { toggle } from './reports-page';
import { SessionService } from './session';

interface User {
  id: number;
  username: string;
  displayName: string;
  status: string;
  roles: string[];
}
interface ActiveSession {
  id: string;
  username: string;
  createdAt: string;
  lastAccessAt: string;
  expiresAt: string;
}
interface AuditEvent {
  id: number;
  occurredAt: string;
  category: string;
  action: string;
  outcome: string;
  actorName: string | null;
  targetType: string | null;
  targetId: string | null;
  reason: string | null;
}

const USERS = '/api/v1/users';
const SESSIONS = `${USERS}/sessions`;
export const CATEGORIES = [
  ['SECURITY', 'Security and sensitive actions'],
  ['CONFIG', 'Configuration and approvals'],
  ['JOB_CONTROL', 'Job controls'],
  ['EXPORT', 'Exports'],
];

// UI-16 (PR-F037, PR-F038): user and role administration (MANAGE_USERS) and the append-only audit log (VIEW_AUDIT).
// Each part loads only for its permission; the server enforces both. Active sessions (MANAGE_USERS) can be ended.
@Component({
  imports: [LoadState, Pager, DatePipe, ReactiveFormsModule],
  selector: 'app-admin-page',
  template: `
    <h1>Users, roles and audit</h1>
    <app-load-state [loader]="ld" />
    @if (message(); as m) {
      <p role="status">{{ m }}</p>
    }
    @if (manage) {
      <table>
        <caption>
          Users
        </caption>
        <thead>
          <tr>
            <th scope="col">Username</th>
            <th scope="col">Name</th>
            <th scope="col">Status</th>
            <th scope="col">Roles</th>
            <th scope="col">Actions</th>
          </tr>
        </thead>
        <tbody>
          @for (u of users(); track u.id) {
            <tr>
              <th scope="row">{{ u.username }}</th>
              <td>{{ u.displayName }}</td>
              <td>{{ u.status }}</td>
              <td>
                @for (r of u.roles; track r) {
                  {{ r }}
                  <button
                    type="button"
                    (click)="revoke(u, r)"
                    [attr.aria-label]="'Revoke ' + r + ' from ' + u.username"
                  >
                    Revoke
                  </button>
                } @empty {
                  No roles.
                }
              </td>
              <td>
                <label [for]="'grant-' + u.id">Role to grant to {{ u.username }}</label>
                <select [id]="'grant-' + u.id" #g>
                  @for (r of roles(); track r) {
                    <option [value]="r">{{ r }}</option>
                  }
                </select>
                <button type="button" (click)="grant(u, g.value)">Grant</button>
                <button type="button" (click)="setStatus(u)">
                  {{ u.status === 'DISABLED' ? 'Enable' : 'Disable' }}
                </button>
                @if (u.status === 'LOCKED') {
                  <button type="button" (click)="unlock(u)">Unlock</button>
                }
              </td>
            </tr>
          }
        </tbody>
      </table>

      <form [formGroup]="form" (ngSubmit)="create()" aria-labelledby="new-user">
        <h2 id="new-user">New user</h2>
        <p>
          <label for="nu-username">Username (lower case, 3-100 characters)</label>
          <input id="nu-username" formControlName="username" maxlength="100" autocomplete="off" />
        </p>
        <p>
          <label for="nu-name">Display name</label>
          <input id="nu-name" formControlName="displayName" maxlength="200" />
        </p>
        <p>
          <label for="nu-password"
            >Initial password (12+ characters, 3 of 4 character classes)</label
          >
          <input
            id="nu-password"
            type="password"
            formControlName="password"
            autocomplete="new-password"
          />
        </p>
        <fieldset>
          <legend>Roles</legend>
          @for (r of roles(); track r) {
            <input
              type="checkbox"
              [id]="'nu-' + r"
              [checked]="newRoles().includes(r)"
              (change)="toggle(newRoles, r)"
            />
            <label [for]="'nu-' + r">{{ r }}</label>
          }
        </fieldset>
        <button type="submit" [disabled]="form.invalid">Create user</button>
      </form>
    }
    @if (audit) {
      <h2>Audit log</h2>
      <form [formGroup]="filter" (ngSubmit)="search(0)" aria-label="Audit filters">
        <label for="au-category">Category</label>
        <select id="au-category" formControlName="category">
          <option value="">All</option>
          @for (c of categories; track c[0]) {
            <option [value]="c[0]">{{ c[1] }}</option>
          }
        </select>
        <label for="au-outcome">Outcome</label>
        <select id="au-outcome" formControlName="outcome">
          <option value="">All</option>
          @for (o of ['SUCCESS', 'DENIED', 'FAILURE']; track o) {
            <option [value]="o">{{ o }}</option>
          }
        </select>
        <label for="au-action">Action</label>
        <input id="au-action" formControlName="action" maxlength="64" />
        <label for="au-actor">Actor</label>
        <input id="au-actor" formControlName="actor" maxlength="100" />
        <button type="submit">Filter</button>
      </form>
      @if (events(); as p) {
        <table>
          <caption>
            Audit events (newest first)
          </caption>
          <thead>
            <tr>
              <th scope="col">Time (UTC)</th>
              <th scope="col">Category</th>
              <th scope="col">Action</th>
              <th scope="col">Outcome</th>
              <th scope="col">Actor</th>
              <th scope="col">Target</th>
              <th scope="col">Reason</th>
            </tr>
          </thead>
          <tbody>
            @for (e of p.items; track e.id) {
              <tr>
                <td>{{ e.occurredAt | date: 'yyyy-MM-dd HH:mm:ss' : 'UTC' }}</td>
                <td>{{ e.category }}</td>
                <td>{{ e.action }}</td>
                <td>{{ e.outcome }}</td>
                <td>{{ e.actorName ?? 'system' }}</td>
                <td>{{ e.targetType }} {{ e.targetId }}</td>
                <td>{{ e.reason }}</td>
              </tr>
            } @empty {
              <tr>
                <td colspan="7">No matching events.</td>
              </tr>
            }
          </tbody>
        </table>
        <app-pager [page]="p" label="Audit pages" (go)="search($event)" />
      }
    }
    @if (manage) {
      <h2>Active sessions</h2>
      <p>
        <button type="button" (click)="loadSessions()">Refresh sessions</button>
      </p>
      <table>
        <caption>
          Signed-in sessions (latest activity first)
        </caption>
        <thead>
          <tr>
            <th scope="col">User</th>
            <th scope="col">Signed in (UTC)</th>
            <th scope="col">Last activity (UTC)</th>
            <th scope="col">Expires (UTC)</th>
            <th scope="col">Action</th>
          </tr>
        </thead>
        <tbody>
          @for (s of sessions(); track s.id) {
            <tr>
              <th scope="row">{{ s.username }}</th>
              <td>{{ s.createdAt | date: 'yyyy-MM-dd HH:mm:ss' : 'UTC' }}</td>
              <td>{{ s.lastAccessAt | date: 'yyyy-MM-dd HH:mm:ss' : 'UTC' }}</td>
              <td>{{ s.expiresAt | date: 'yyyy-MM-dd HH:mm:ss' : 'UTC' }}</td>
              <td>
                <button
                  type="button"
                  (click)="endSession(s)"
                  [attr.aria-label]="'End session of ' + s.username + ' signed in ' + s.createdAt"
                >
                  End session
                </button>
              </td>
            </tr>
          } @empty {
            <tr>
              <td colspan="5">No active sessions.</td>
            </tr>
          }
        </tbody>
      </table>
    }
  `,
})
export class AdminPage {
  private readonly session = inject(SessionService);
  private readonly fb = inject(FormBuilder).nonNullable;
  protected readonly ld = new Loader();
  protected readonly manage = this.session.can(['MANAGE_USERS']);
  protected readonly audit = this.session.can(['VIEW_AUDIT']);
  protected readonly categories = CATEGORIES;
  protected readonly toggle = toggle;
  protected readonly users = signal<User[]>([]);
  protected readonly sessions = signal<ActiveSession[]>([]);
  protected readonly roles = signal<string[]>([]);
  protected readonly newRoles = signal<string[]>([]);
  protected readonly events = signal<Page<AuditEvent> | null>(null);
  protected readonly message = signal('');
  protected readonly form = this.fb.group({
    username: this.fb.control('', Validators.required),
    displayName: this.fb.control('', Validators.required),
    password: this.fb.control('', Validators.required),
  });
  protected readonly filter = this.fb.group({ category: '', outcome: '', action: '', actor: '' });

  constructor() {
    if (this.manage)
      void this.ld.run(async () => {
        this.roles.set(await this.ld.get(`${USERS}/roles`));
        this.users.set(await this.ld.get(USERS));
        this.sessions.set(await this.ld.get(SESSIONS));
      });
    if (this.audit) void this.search(0);
  }

  protected loadSessions() {
    return this.ld.run(async () => this.sessions.set(await this.ld.get(SESSIONS)));
  }

  // The server audits the revoke; the user can sign in again.
  protected endSession(s: ActiveSession) {
    this.message.set('');
    return this.ld.run(
      async () => {
        await this.ld.write('DELETE', `${SESSIONS}/${s.id}`);
        this.message.set(`Session of ${s.username} ended.`);
        this.sessions.set(await this.ld.get(SESSIONS));
      },
      'The change failed. Try again.',
      true,
    );
  }

  protected search(page: number) {
    const params = Object.fromEntries(
      Object.entries(this.filter.getRawValue()).filter(([, v]) => v.trim()),
    );
    return this.ld.run(async () =>
      this.events.set(await this.ld.get('/api/v1/audit', { ...params, page, size: 50 })),
    );
  }

  // Writes show the server's reason inline (403 included: e.g. changing your own roles is refused).
  private act(method: 'POST' | 'PUT' | 'DELETE', url: string, done: string, body?: unknown) {
    this.message.set('');
    return this.ld.run(
      async () => {
        await this.ld.write(method, url, body);
        this.message.set(done);
        this.users.set(await this.ld.get(USERS));
      },
      'The change failed. Try again.',
      true,
    );
  }

  protected grant(u: User, role: string) {
    return this.act('PUT', `${USERS}/${u.id}/roles/${role}`, `${role} granted to ${u.username}.`);
  }

  protected revoke(u: User, role: string) {
    return this.act(
      'DELETE',
      `${USERS}/${u.id}/roles/${role}`,
      `${role} revoked from ${u.username}.`,
    );
  }

  protected setStatus(u: User) {
    const status = u.status === 'DISABLED' ? 'ACTIVE' : 'DISABLED';
    return this.act('PUT', `${USERS}/${u.id}/status`, `${u.username} is now ${status}.`, {
      status,
    });
  }

  protected unlock(u: User) {
    return this.act('POST', `${USERS}/${u.id}/unlock`, `${u.username} unlocked.`);
  }

  protected async create() {
    const v = this.form.getRawValue();
    await this.act('POST', USERS, `User ${v.username} created.`, { ...v, roles: this.newRoles() });
    if (!this.ld.error()) {
      this.form.reset();
      this.newRoles.set([]);
    }
  }
}
