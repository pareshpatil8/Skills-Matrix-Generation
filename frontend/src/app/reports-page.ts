import { DatePipe } from '@angular/common';
import { Component, signal, WritableSignal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Advisory, Loader, LoadState, Page } from './api';

interface Job {
  id: number;
  format: string;
  status: string;
  error: string | null;
  request: {
    fields: string[];
    mask: boolean;
    snapshotIds: number[];
    teamId: number | null;
    developerId: number | null;
  };
  createdAt: string;
  expiresAt: string | null;
}
interface Snapshot {
  id: number;
  runId: number;
  finalizedAt: string;
}

const BASE = '/api/v1/reports/exports';
const FIELDS = [
  ['DEVELOPER', 'Developer name'],
  ['USERNAME', 'Username'],
  ['COMPETENCY', 'Competency'],
  ['EVIDENCE_STATE', 'Evidence state'],
  ['PROFICIENCY', 'Proficiency'],
  ['ECI', 'ECI'],
  ['AS_OF', 'As of'],
  ['STATUS', 'Publication status'],
  ['METHODOLOGY', 'Methodology'],
  ['SCOPE', 'Assessment scope'],
];

export const toggle = <T>(s: WritableSignal<T[]>, v: T) =>
  s.update((a) => (a.includes(v) ? a.filter((x) => x !== v) : [...a, v]));

// UI-15 (PR-F039, DRD 216/223): governed exports. The server renders the file as a job, labels it with methodology,
// status, time and requester, and audits every request; a file can be downloaded once before it expires.
@Component({
  imports: [Advisory, LoadState, DatePipe, FormsModule],
  selector: 'app-reports-page',
  template: `
    <h1>Reports and exports</h1>
    <app-advisory />
    <app-load-state [loader]="ld" />
    <form (ngSubmit)="submit()" aria-labelledby="ex-title">
      <h2 id="ex-title">New export</h2>
      <fieldset>
        <legend>Fields</legend>
        @for (f of fields; track f[0]) {
          <p>
            <input
              type="checkbox"
              [id]="'ex-' + f[0]"
              [checked]="chosen().includes(f[0])"
              (change)="toggle(chosen, f[0])"
            />
            <label [for]="'ex-' + f[0]">{{ f[1] }}</label>
          </p>
        }
        <p>Raw code and evidence text are never exported.</p>
      </fieldset>
      <p>
        <input
          type="checkbox"
          id="ex-mask"
          [checked]="mask()"
          (change)="mask.set($any($event.target).checked)"
        />
        <label for="ex-mask">Mask names and identities (stable pseudonyms in each file)</label>
      </p>
      <fieldset>
        <legend>Format</legend>
        @for (f of ['XLSX', 'PDF']; track f) {
          <input
            type="radio"
            name="ex-format"
            [id]="'ex-' + f"
            [checked]="format() === f"
            (change)="format.set(f)"
          />
          <label [for]="'ex-' + f">{{ f === 'XLSX' ? 'Excel (XLSX)' : 'PDF' }}</label>
        }
      </fieldset>
      <fieldset>
        <legend>Scope: finalized snapshots (none chosen: the current published profile)</legend>
        @for (s of lookups()?.snapshots; track s.id) {
          <p>
            <input
              type="checkbox"
              [id]="'ex-s' + s.id"
              [checked]="snapshotIds().includes(s.id)"
              (change)="toggle(snapshotIds, s.id)"
            />
            <label [for]="'ex-s' + s.id"
              >Snapshot #{{ s.id }} (run #{{ s.runId }}, finalized
              {{ s.finalizedAt | date: 'yyyy-MM-dd HH:mm' : 'UTC' }} UTC)</label
            >
          </p>
        } @empty {
          <p>No finalized snapshots.</p>
        }
        <p>
          <label for="ex-team">Team</label>
          <select id="ex-team" (change)="teamId.set(+$any($event.target).value)">
            <option value="">All teams</option>
            @for (t of lookups()?.teams; track t.id) {
              <option [value]="t.id">{{ t.name }}</option>
            }
          </select>
        </p>
        <p>
          <label for="ex-dev">Developer ID (optional)</label>
          <input
            id="ex-dev"
            type="number"
            min="1"
            (input)="developerId.set(+$any($event.target).value)"
          />
        </p>
      </fieldset>
      @if (message(); as m) {
        <p role="status">{{ m }}</p>
      }
      <button type="submit" [disabled]="chosen().length === 0 || ld.loading()">
        Request export
      </button>
    </form>

    <table>
      <caption>
        Your exports (newest first)
        <button type="button" (click)="load()">Refresh</button>
      </caption>
      <thead>
        <tr>
          <th scope="col">Export</th>
          <th scope="col">Requested (UTC)</th>
          <th scope="col">Format</th>
          <th scope="col">Scope</th>
          <th scope="col">Fields</th>
          <th scope="col">Masked</th>
          <th scope="col">Status</th>
          <th scope="col">File</th>
        </tr>
      </thead>
      <tbody>
        @for (j of jobs(); track j.id) {
          <tr>
            <th scope="row">#{{ j.id }}</th>
            <td>{{ j.createdAt | date: 'yyyy-MM-dd HH:mm' : 'UTC' }}</td>
            <td>{{ j.format }}</td>
            <td>{{ scope(j) }}</td>
            <td>{{ j.request.fields.join(', ') }}</td>
            <td>{{ j.request.mask ? 'Yes' : 'No' }}</td>
            <td>{{ j.status }}{{ j.error ? ': ' + j.error : '' }}</td>
            <td>
              @if (j.status === 'READY') {
                <button
                  type="button"
                  (click)="download(j)"
                  [attr.aria-label]="'Download export ' + j.id"
                >
                  Download
                </button>
                (once, until {{ j.expiresAt | date: 'HH:mm' : 'UTC' }} UTC)
              }
            </td>
          </tr>
        } @empty {
          <tr>
            <td colspan="8">No exports yet.</td>
          </tr>
        }
      </tbody>
    </table>
  `,
})
export class ReportsPage {
  protected readonly ld = new Loader();
  protected readonly fields = FIELDS;
  protected readonly toggle = toggle;
  protected readonly chosen = signal(FIELDS.map((f) => f[0]));
  protected readonly mask = signal(true);
  protected readonly format = signal('XLSX');
  protected readonly snapshotIds = signal<number[]>([]);
  protected readonly teamId = signal(0);
  protected readonly developerId = signal(0);
  protected readonly lookups = signal<{
    snapshots: Snapshot[];
    teams: { id: number; name: string }[];
  } | null>(null);
  protected readonly jobs = signal<Job[]>([]);
  protected readonly message = signal('');

  constructor() {
    void this.ld.run(async () => {
      const snapshots = (await this.ld.get<Page<Snapshot>>('/api/v1/snapshots')).items;
      this.lookups.set({ snapshots, teams: await this.ld.get('/api/v1/teams') });
      this.jobs.set(await this.ld.get(BASE));
    });
  }

  protected load() {
    return this.ld.run(async () => this.jobs.set(await this.ld.get(BASE)));
  }

  protected scope(j: Job) {
    const r = j.request;
    return [
      r.snapshotIds.length ? `Snapshots ${r.snapshotIds.join(', ')}` : 'Current profile',
      r.teamId && `team #${r.teamId}`,
      r.developerId && `developer #${r.developerId}`,
    ]
      .filter(Boolean)
      .join(', ');
  }

  protected submit() {
    this.message.set('');
    return this.ld.run(async () => {
      const r = (await this.ld.write('POST', BASE, {
        format: this.format(),
        fields: FIELDS.map((f) => f[0]).filter((f) => this.chosen().includes(f)),
        mask: this.mask(),
        snapshotIds: this.snapshotIds(),
        teamId: this.teamId() || null,
        developerId: this.developerId() || null,
      })) as { jobId: number };
      this.message.set(`Export #${r.jobId} queued. Refresh the list to see when it is ready.`);
      this.jobs.set(await this.ld.get(BASE));
    }, 'The export request failed. Try again.');
  }

  protected download(j: Job) {
    return this.ld.run(async () => {
      const a = document.createElement('a');
      a.href = URL.createObjectURL(await this.ld.blob(`${BASE}/${j.id}/file`));
      a.download = `smg-export-${j.id}.${j.format.toLowerCase()}`;
      a.click();
      URL.revokeObjectURL(a.href);
      this.jobs.set(await this.ld.get(BASE));
    }, 'The download failed: the file may have expired or been downloaded already. Request a new export.');
  }
}
