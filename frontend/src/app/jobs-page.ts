import { DatePipe, KeyValuePipe } from '@angular/common';
import { Component, OnDestroy, signal } from '@angular/core';
import { Loader, LoadState, Page, Pager } from './api';

interface Run {
  id: number;
  runType: string;
  scopeKey: string;
  executionState: string;
  publicationState: string;
  createdAt: string;
}
interface Status {
  runId: number;
  paused: boolean;
  lastEventId: number;
  tasks: Record<string, number>;
}
interface Event {
  id: number;
  type: string;
  state: string;
}

interface View {
  status: Status;
  events: Event[];
  live: string;
  polling: boolean;
  confirming: boolean;
  message: string;
}

export const POLL_MS = 5000;
const CONNECTED = 'Live updates connected.';

// UI-10 (PR-F015, PR-F036, T-UI-01): run queue, live progress over SSE and job controls. Events are applied by
// sequence (id > cursor), never assumed exactly-once. On a dropped stream the page polls the REST replay from the last
// sequence plus the status snapshot, so the state shown stays accurate.
@Component({
  imports: [LoadState, Pager, DatePipe, KeyValuePipe],
  selector: 'app-jobs-page',
  template: `
    <h1>Job operations</h1>
    <app-load-state [loader]="ld" />
    @if (runs(); as p) {
      <table>
        <caption>
          Runs (newest first)
        </caption>
        <thead>
          <tr>
            <th scope="col">Run</th>
            <th scope="col">Type</th>
            <th scope="col">Scope</th>
            <th scope="col">Execution</th>
            <th scope="col">Publication</th>
            <th scope="col">Created (UTC)</th>
            <th scope="col">Action</th>
          </tr>
        </thead>
        <tbody>
          @for (r of p.items; track r.id) {
            <tr>
              <th scope="row">#{{ r.id }}</th>
              <td>{{ r.runType }}</td>
              <td>{{ r.scopeKey }}</td>
              <td>{{ r.executionState }}</td>
              <td>{{ r.publicationState }}</td>
              <td>{{ r.createdAt | date: 'yyyy-MM-dd HH:mm' : 'UTC' }}</td>
              <td>
                <button type="button" (click)="open(r.id)" [attr.aria-label]="'Open run ' + r.id">
                  Open
                </button>
              </td>
            </tr>
          } @empty {
            <tr>
              <td colspan="7">No runs.</td>
            </tr>
          }
        </tbody>
      </table>
      <app-pager [page]="p" label="Run pages" (go)="page($event)" />
    }
    @if (view(); as v) {
      <section aria-labelledby="run-title">
        <h2 id="run-title">Run #{{ v.status.runId }}{{ v.status.paused ? ' (paused)' : '' }}</h2>
        <p role="status">{{ v.live }}</p>
        @if (v.polling) {
          <button type="button" (click)="reconnect(v.status.runId)">Reconnect live updates</button>
        }
        <table>
          <caption>
            Tasks by state
          </caption>
          <thead>
            <tr>
              <th scope="col">State</th>
              <th scope="col">Tasks</th>
            </tr>
          </thead>
          <tbody>
            @for (t of v.status.tasks | keyvalue; track t.key) {
              <tr>
                <th scope="row">{{ t.key }}</th>
                <td>{{ t.value }}</td>
              </tr>
            } @empty {
              <tr>
                <td colspan="2">No tasks.</td>
              </tr>
            }
          </tbody>
        </table>
        <h3>Controls</h3>
        @if (v.message; as m) {
          <p role="status">{{ m }}</p>
        }
        @for (a of ['pause', 'resume', 'retry']; track a) {
          <button type="button" (click)="control(v.status.runId, a)">{{ a }}</button>
        }
        @if (v.confirming) {
          <p role="alert">
            Cancel run #{{ v.status.runId }}? Its queued and running tasks stop.
            <button type="button" (click)="control(v.status.runId, 'cancel')">
              Yes, cancel the run
            </button>
            <button type="button" (click)="patch({ confirming: false })">Keep running</button>
          </p>
        } @else {
          <button type="button" (click)="patch({ confirming: true })">cancel</button>
        }
        <p>
          <label for="job-priority">Priority (-1000 to 1000)</label>
          <input
            id="job-priority"
            type="number"
            min="-1000"
            max="1000"
            [value]="priority()"
            (input)="priority.set($any($event.target).value)"
          />
          <button type="button" (click)="prioritize(v.status.runId)">Set priority</button>
        </p>
        <ol aria-label="Progress events (latest last)">
          @for (e of v.events; track e.id) {
            <li>#{{ e.id }} {{ e.type }} {{ e.state }}</li>
          }
        </ol>
      </section>
    }
  `,
})
export class JobsPage implements OnDestroy {
  protected readonly ld = new Loader();
  protected readonly runs = signal<Page<Run> | null>(null);
  protected readonly view = signal<View | null>(null);
  protected readonly priority = signal('0');
  private cursor = 0;
  private source: EventSource | null = null;
  private timer: ReturnType<typeof setInterval> | undefined;

  constructor() {
    void this.page(0);
  }

  ngOnDestroy() {
    this.stop();
  }

  protected page(n: number) {
    return this.ld.run(async () =>
      this.runs.set(await this.ld.get('/api/v1/assessment-runs', { page: n, size: 20 })),
    );
  }

  protected patch(p: Partial<View>) {
    this.view.update((v) => ({ ...v!, ...p }));
  }

  protected async open(runId: number) {
    this.stop();
    this.view.set(null);
    await this.ld.run(async () => {
      const status = await this.status(runId);
      this.view.set({
        status,
        events: [],
        live: CONNECTED,
        polling: false,
        confirming: false,
        message: '',
      });
    });
    if (this.view()) this.connect(runId);
  }

  // The snapshot's lastEventId is read before its counts, so only later events need applying.
  private async status(runId: number) {
    const s = await this.ld.get<Status>(`/api/v1/runs/${runId}/status`);
    this.cursor = s.lastEventId;
    return s;
  }

  private refresh(runId: number) {
    return this.ld.run(async () => this.patch({ status: await this.status(runId) }));
  }

  protected reconnect(runId: number) {
    this.patch({ live: CONNECTED, polling: false });
    this.connect(runId);
  }

  private connect(runId: number) {
    this.stop();
    const es = new EventSource(`/api/v1/events/stream?runId=${runId}&after=${this.cursor}`);
    for (const type of ['TASK_STATUS', 'RUN_CONTROL'])
      es.addEventListener(type, (e) => {
        const m = e as MessageEvent;
        this.apply(runId, [{ id: Number(m.lastEventId), type, state: m.data }]);
      });
    es.onerror = () => {
      this.stop();
      this.patch({
        polling: true,
        live: `Live updates disconnected: checking every ${POLL_MS / 1000} seconds.`,
      });
      this.timer = setInterval(() => void this.poll(runId), POLL_MS);
    };
    this.source = es;
  }

  private stop() {
    this.source?.close();
    this.source = null;
    clearInterval(this.timer);
  }

  private async poll(runId: number) {
    try {
      const p = await this.ld.get<{ events: { id: number; type: string; state: unknown }[] }>(
        '/api/v1/events',
        { runId, after: this.cursor },
      );
      this.apply(
        runId,
        p.events.map((e) => ({ ...e, state: JSON.stringify(e.state) })),
      );
    } catch {
      this.patch({ live: 'Live updates disconnected and the server did not answer: retrying.' });
    }
  }

  // Duplicates and replays (id <= cursor) are dropped; anything new triggers a canonical status read.
  private apply(runId: number, incoming: Event[]) {
    const fresh = incoming.filter((e) => e.id > this.cursor);
    if (!fresh.length) return;
    this.cursor = fresh[fresh.length - 1].id;
    this.patch({ events: [...this.view()!.events, ...fresh].slice(-50) });
    void this.refresh(runId);
  }

  protected control(runId: number, action: string) {
    this.patch({ confirming: false });
    return this.ld.run(
      async () => {
        const r = (await this.ld.write('POST', `/api/v1/jobs/runs/${runId}/${action}`)) as {
          tasks: number;
        };
        this.patch({ message: `${action}: applied to ${r.tasks} tasks.` });
        await this.refresh(runId);
      },
      'The job control failed. Try again.',
      true,
    );
  }

  protected prioritize(runId: number) {
    return this.ld.run(
      async () => {
        const r = (await this.ld.write('PUT', `/api/v1/jobs/runs/${runId}/priority`, {
          value: Number(this.priority()),
        })) as { tasks: number };
        this.patch({ message: `priority ${this.priority()}: applied to ${r.tasks} tasks.` });
      },
      'The priority change failed. Use a whole number from -1000 to 1000.',
      true,
    );
  }
}
