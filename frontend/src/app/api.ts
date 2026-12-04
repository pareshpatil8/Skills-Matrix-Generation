import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { Component, EventEmitter, inject, Input, Output, signal } from '@angular/core';
import { FormGroup } from '@angular/forms';
import { Router } from '@angular/router';
import { firstValueFrom } from 'rxjs';

// Shared pieces of the read-only management pages (UI-02..UI-06).
export interface Page<T> {
  items: T[];
  total: number;
  page: number;
  size: number;
}
export interface RunCoverage {
  tasks: number;
  succeeded: number;
  limitedSources: string[];
}
export interface Scored {
  evidenceState: string;
  proficiency: number | null;
  insufficientReason: string | null;
}

// Loading and error state of a page: 403 goes to access-denied, any other failure shows a message.
export class Loader {
  private readonly http = inject(HttpClient);
  private readonly router = inject(Router);
  readonly loading = signal(false);
  readonly error = signal('');

  get<T>(url: string, params: Record<string, string | number> = {}) {
    return firstValueFrom(this.http.get<T>(url, { params }));
  }

  blob(url: string) {
    return firstValueFrom(this.http.get(url, { responseType: 'blob' }));
  }

  write(
    method: 'POST' | 'PUT' | 'DELETE',
    url: string,
    body?: unknown,
    headers: Record<string, string> = {},
  ) {
    return firstValueFrom(this.http.request(method, url, { body, headers }));
  }

  // 400/409/422 carry the server's reason (shown inline); other failures show `failure`.
  // reason403: the user holds the permission, so a 403 is a business refusal with a reason (four-eyes), shown inline.
  async run(
    work: () => Promise<void>,
    failure = 'Could not load the data. Reload the page to try again.',
    reason403 = false,
  ) {
    this.loading.set(true);
    this.error.set('');
    try {
      await work();
    } catch (e) {
      const { status, error } = e as HttpErrorResponse;
      if (status === 403 && !reason403) void this.router.navigateByUrl('/access-denied');
      else
        this.error.set(
          [400, 409, 422, 403].includes(status) && error?.detail ? error.detail : failure,
        );
    }
    this.loading.set(false);
  }
}

// PR-F059, DRD 19: the permissible-use and observation-bias warning shown on every page that presents results.
export const ADVISORY =
  'Evidence-based engineering advisory; does not measure all dimensions of professional performance. ' +
  'No score means incomplete coverage, not low proficiency. Not for sole use in adverse employment decisions.';

@Component({
  selector: 'app-advisory',
  template: `<aside role="note">{{ text }}</aside>`,
})
export class Advisory {
  protected readonly text = ADVISORY;
}

@Component({
  selector: 'app-load-state',
  template: `@if (loader.loading()) {
      <p role="status">Loading…</p>
    }
    @if (loader.error(); as e) {
      <p role="alert">{{ e }}</p>
    }`,
})
export class LoadState {
  // Decorator inputs: the JIT test compiler does not see signal inputs.
  @Input({ required: true }) loader!: Loader;
}

@Component({
  selector: 'app-pager',
  template: `@if (last() > 0) {
    <nav [attr.aria-label]="label">
      <button type="button" [disabled]="page.page === 0" (click)="go.emit(page.page - 1)">
        Previous
      </button>
      Page {{ page.page + 1 }} of {{ last() + 1 }}
      <button type="button" [disabled]="page.page >= last()" (click)="go.emit(page.page + 1)">
        Next
      </button>
    </nav>
  }`,
})
export class Pager {
  @Input({ required: true }) page!: Page<unknown>;
  @Input({ required: true }) label!: string;
  @Output() readonly go = new EventEmitter<number>();
  protected last() {
    return Math.ceil(this.page.total / this.page.size) - 1;
  }
}

// AT-15: only a FINALIZED run (it SUCCEEDED) is complete; anything else is labeled, never shown as complete.
export const runLabel = (publicationState: string) =>
  publicationState === 'FINALIZED'
    ? 'Complete'
    : publicationState === 'PARTIALLY_PUBLISHED'
      ? 'Provisional: assessment incomplete'
      : 'Incomplete: not published';

// AT-09, DRD 491: an absent proficiency is a status with its reason, never a number or 0/10.
export const proficiency = (r: Scored) =>
  r.proficiency === null
    ? `No score (${r.evidenceState}): ${r.insufficientReason ?? 'no reason recorded'}`
    : `${r.proficiency}/10`;

export const coverage = (c: RunCoverage) =>
  `${c.succeeded} of ${c.tasks} tasks succeeded; limited sources: ${c.limitedSources.join(', ') || 'none'}`;

// UI-07/UI-08: one canonical result; MISSING means no result at all.
export interface Cell {
  competencyId: number;
  scoreId: number | null;
  proficiency: number | null;
  eci: number | null;
  evidenceState: string;
  lowEci: boolean;
  methodologyId: number | null;
  scopeKey: string | null;
  asOf: string | null;
}
export interface Priority {
  competencyId: number;
  competency: string;
  targeted: number;
  below: number;
  unknown: number;
  meanGap: number | null;
  priority: number | null;
  mixed: boolean;
}
export interface Gap {
  competencyId: number;
  competency: string;
  target: number;
  status: string;
  gap: number | null;
  result: Cell;
}
export interface RoleGaps {
  asOf: string;
  lowEciThreshold: number;
  developers: Page<{
    developerId: number;
    displayName: string;
    roleCode: string | null;
    gaps: Gap[];
  }>;
  priorities: Priority[];
  unknowns: Priority[];
}

// State as a symbol pattern and text, never colour alone: ■ scored, ▨ scored with low current ECI, □ no score.
export const cellText = (c: Cell, lowEciThreshold: number) =>
  c.proficiency === null
    ? `□ No score (${c.evidenceState})`
    : `${c.lowEci ? '▨' : '■'} ${c.proficiency}/10, ECI ${c.eci ?? 'n/a'}${c.lowEci ? `, low ECI (< ${lowEciThreshold})` : ''}`;
// DRD 195: which methodology, scope and date a result comes from (results of different ones are not comparable).
export const cellBasis = (c: Cell) =>
  c.scoreId === null
    ? 'No result'
    : `Methodology version ${c.methodologyId}, scope ${c.scopeKey}, as of ${c.asOf!.slice(0, 10)}`;
// Form helpers shared by the administration pages: the touched-and-invalid fields, and a link click that focuses one.
export const fieldErrors = (g: FormGroup, labels: Record<string, string>) =>
  Object.keys(g.controls)
    .filter((n) => g.controls[n].touched && g.controls[n].invalid)
    .map((name) => ({ name, text: `${labels[name]} is missing or not valid.` }));

export const focusField = (e: Event, id: string) => {
  e.preventDefault();
  document.getElementById(id)!.focus();
};
// The server's RFC 9457 detail for a rejected change (its validation reason), else a generic message.
export const problem = (e: unknown) =>
  ((e as HttpErrorResponse).error as { detail?: string } | null)?.detail ??
  'The server rejected the request. Check the values and your permissions, then try again.';
