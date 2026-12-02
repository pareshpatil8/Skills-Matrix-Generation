import { DatePipe } from '@angular/common';
import { Component, EventEmitter, inject, Input, OnInit, Output, signal } from '@angular/core';
import {
  FormBuilder,
  FormGroup,
  ReactiveFormsModule,
  ValidatorFn,
  Validators,
} from '@angular/forms';
import { fieldErrors, focusField, Loader, LoadState } from './api';
import { SessionService } from './session';

type Row = Record<string, string | number | null>;
interface Version {
  id: number;
  name: string;
  status: 'DRAFT' | 'ACTIVE' | 'RETIRED';
  experimental: boolean;
  approvedBy: string | null;
  activatedAt: string | null;
}
interface Tree {
  version: Version;
  model: { technologies: Row[]; competencies: Row[]; indicators: Row[]; roleTargets: Row[] };
}
interface Candidate {
  id: number;
  technologyCode: string;
  code: string;
  name: string;
  rationale: string | null;
  evidenceCount: number;
}
interface Rejected {
  sheet: string;
  row: number;
  column: string;
  kind: string;
}

const CODE = [Validators.required, Validators.pattern(/^[A-Z0-9][A-Z0-9_]{0,63}$/)];
const NAME = [Validators.required, Validators.maxLength(200)];
const LEVEL = [Validators.required, Validators.pattern(/^([0-9]|10)$/)];
const VERSION_NAME = [Validators.required, Validators.maxLength(100)];

interface Field {
  name: string;
  label: string;
  validators: ValidatorFn[];
  type: 'text' | 'number';
}
// keys identify a row (read-only while editing); item is the row's path below the version; upsert: PUT of the whole row.
interface Spec {
  id: string;
  title: string;
  fields: Field[];
  keys: string[];
  coll: string;
  item: (r: Row) => string;
  upsert?: true;
}
const text = (name: string, label: string, validators: ValidatorFn[]): Field => ({
  name,
  label,
  validators,
  type: 'text',
});

const TECH: Spec = {
  id: 'tech',
  title: 'Technologies',
  fields: [text('code', 'Code', CODE), text('name', 'Name', NAME)],
  keys: ['code'],
  coll: 'technologies',
  item: (r) => `technologies/${r['code']}`,
};
const COMP: Spec = {
  id: 'comp',
  title: 'Competencies',
  fields: [
    text('technologyCode', 'Technology code', CODE),
    text('code', 'Code', CODE),
    text('name', 'Name', NAME),
  ],
  keys: ['technologyCode', 'code'],
  coll: 'competencies',
  item: (r) => `competencies/${r['code']}`,
};
const IND: Spec = {
  id: 'ind',
  title: 'Indicators',
  fields: [
    text('competencyCode', 'Competency code', CODE),
    text('code', 'Code', CODE),
    text('name', 'Name', NAME),
    text('description', 'Description', [Validators.maxLength(1000)]),
  ],
  keys: ['competencyCode', 'code'],
  coll: 'indicators',
  item: (r) => `indicators/${r['competencyCode']}/${r['code']}`,
};
const TARGET: Spec = {
  id: 'target',
  title: 'Role targets',
  fields: [
    text('roleCode', 'Role code', CODE),
    text('competencyCode', 'Competency code', CODE),
    { name: 'targetLevel', label: 'Target level (0 to 10)', validators: LEVEL, type: 'number' },
  ],
  keys: ['roleCode', 'competencyCode'],
  coll: 'role-targets',
  item: (r) => `role-targets/${r['roleCode']}/${r['competencyCode']}`,
  upsert: true,
};

const BASE = '/api/v1/taxonomy/versions';

// Add, edit and delete the rows of one taxonomy table on a DRAFT version (PR-F004); the server enforces DRAFT-only.
@Component({
  imports: [ReactiveFormsModule],
  selector: 'app-taxonomy-editor',
  template: `
    <h3>{{ spec.title }}</h3>
    <table>
      <caption>
        {{
          spec.title
        }}
      </caption>
      <thead>
        <tr>
          @for (f of spec.fields; track f.name) {
            <th scope="col">{{ f.label }}</th>
          }
          @if (editable) {
            <th scope="col">Actions</th>
          }
        </tr>
      </thead>
      <tbody>
        @for (r of rows; track $index) {
          <tr>
            @for (f of spec.fields; track f.name) {
              <td>{{ r[f.name] }}</td>
            }
            @if (editable) {
              <td>
                <button type="button" (click)="edit(r)" [attr.aria-label]="'Edit ' + name(r)">
                  Edit
                </button>
                <button type="button" (click)="remove(r)" [attr.aria-label]="'Delete ' + name(r)">
                  Delete
                </button>
              </td>
            }
          </tr>
        } @empty {
          <tr>
            <td [attr.colspan]="spec.fields.length + (editable ? 1 : 0)">None.</td>
          </tr>
        }
      </tbody>
    </table>
    @if (editable) {
      <form
        [formGroup]="form"
        (ngSubmit)="save()"
        novalidate
        [attr.aria-label]="(editing() ? 'Edit ' : 'Add ') + spec.title"
      >
        <h4>{{ editing() ? 'Edit' : 'Add' }} {{ spec.title.toLowerCase() }}</h4>
        @if (errors().length) {
          <div role="alert">
            <p>Fix the following:</p>
            <ul>
              @for (e of errors(); track e.name) {
                <li>
                  <a href="#" (click)="focus($event, spec.id + '-' + e.name)">{{ e.text }}</a>
                </li>
              }
            </ul>
          </div>
        }
        @for (f of spec.fields; track f.name) {
          <p>
            <label [for]="spec.id + '-' + f.name">{{ f.label }}</label>
            <input
              [id]="spec.id + '-' + f.name"
              [type]="f.type"
              [formControlName]="f.name"
              [attr.aria-invalid]="bad(f.name)"
            />
          </p>
        }
        <button type="submit" [disabled]="ld.loading()">Save</button>
        @if (editing()) {
          <button type="button" (click)="cancel()">Cancel</button>
        }
      </form>
    }
  `,
})
export class TaxonomyEditor implements OnInit {
  // Decorator inputs: the JIT test compiler does not see signal inputs.
  @Input({ required: true }) spec!: Spec;
  @Input({ required: true }) rows!: Row[];
  @Input({ required: true }) versionId!: number;
  @Input({ required: true }) editable!: boolean;
  @Input({ required: true }) ld!: Loader;
  @Output() readonly changed = new EventEmitter<void>();
  protected readonly focus = focusField;
  protected readonly editing = signal(false);
  protected form!: FormGroup;
  private readonly fb = inject(FormBuilder).nonNullable;
  private labels: Record<string, string> = {};

  ngOnInit() {
    this.labels = Object.fromEntries(this.spec.fields.map((f) => [f.name, f.label]));
    this.form = new FormGroup(
      Object.fromEntries(this.spec.fields.map((f) => [f.name, this.fb.control('', f.validators)])),
    );
  }

  protected name(r: Row) {
    return `${this.spec.title.toLowerCase()} ${this.spec.keys.map((k) => r[k]).join(' ')}`;
  }

  protected bad(n: string) {
    return this.form.controls[n].touched && this.form.controls[n].invalid;
  }

  protected errors() {
    return fieldErrors(this.form, this.labels);
  }

  protected edit(r: Row) {
    this.form.reset(Object.fromEntries(this.spec.fields.map((f) => [f.name, r[f.name] ?? ''])));
    this.spec.keys.forEach((k) => this.form.controls[k].disable());
    this.editing.set(true);
  }

  protected cancel() {
    this.spec.keys.forEach((k) => this.form.controls[k].enable());
    this.form.reset();
    this.editing.set(false);
  }

  protected save() {
    this.form.markAllAsTouched();
    if (this.form.invalid) return Promise.resolve();
    const { spec } = this;
    // The inputs are bound dynamically, so a number field still holds text here.
    const raw = this.form.getRawValue();
    const v: Row = Object.fromEntries(
      spec.fields.map((f) => [f.name, f.type === 'number' ? Number(raw[f.name]) : raw[f.name]]),
    );
    const url = `${BASE}/${this.versionId}/`;
    const call = () =>
      spec.upsert
        ? this.ld.write('PUT', url + spec.coll, v)
        : this.editing()
          ? this.ld.write(
              'PUT',
              url + spec.item(v),
              Object.fromEntries(Object.entries(v).filter(([k]) => !spec.keys.includes(k))),
            )
          : this.ld.write('POST', url + spec.coll, v);
    return this.ld.run(async () => {
      await call();
      this.cancel();
      this.changed.emit();
    }, 'The change was not accepted. Check the values and that the version is a draft, then try again.');
  }

  protected remove(r: Row) {
    return this.ld.run(async () => {
      await this.ld.write('DELETE', `${BASE}/${this.versionId}/${this.spec.item(r)}`);
      this.changed.emit();
    }, 'The row could not be deleted. Check that the version is a draft, then try again.');
  }
}

// UI-12 (PR-F004..F006, PR-F041). Only a DRAFT version is editable, matching the server; activation and candidate
// decisions need APPROVE_METHODOLOGY, so those controls are shown only to holders of it.
@Component({
  imports: [ReactiveFormsModule, LoadState, DatePipe, TaxonomyEditor],
  selector: 'app-taxonomy-page',
  template: `
    <h1>Skills and role target administration</h1>
    <app-load-state [loader]="ld" />
    @if (message(); as m) {
      <p role="status">{{ m }}</p>
    }
    @if (rejected().length) {
      <table>
        <caption>
          Rejected rows (nothing was imported)
        </caption>
        <thead>
          <tr>
            <th scope="col">Sheet</th>
            <th scope="col">Row</th>
            <th scope="col">Column</th>
            <th scope="col">Problem</th>
          </tr>
        </thead>
        <tbody>
          @for (e of rejected(); track $index) {
            <tr>
              <td>{{ e.sheet }}</td>
              <td>{{ e.row }}</td>
              <td>{{ e.column }}</td>
              <td>{{ e.kind }}</td>
            </tr>
          }
        </tbody>
      </table>
    }

    <h2>Taxonomy versions</h2>
    <table>
      <caption>
        Taxonomy versions
      </caption>
      <thead>
        <tr>
          <th scope="col">Id</th>
          <th scope="col">Name</th>
          <th scope="col">Status</th>
          <th scope="col">Activated (UTC)</th>
          <th scope="col">Actions</th>
        </tr>
      </thead>
      <tbody>
        @for (v of versions(); track v.id) {
          <tr>
            <th scope="row">#{{ v.id }}</th>
            <td>{{ v.name }}</td>
            <td>{{ v.status }}{{ v.experimental ? ' (experimental)' : '' }}</td>
            <td>
              {{ v.activatedAt ? (v.activatedAt | date: 'yyyy-MM-dd HH:mm' : 'UTC') : 'never' }}
            </td>
            <td>
              <button type="button" (click)="open(v)" [attr.aria-label]="'View ' + v.name">
                View
              </button>
              <button type="button" (click)="download(v)" [attr.aria-label]="'Export ' + v.name">
                Export
              </button>
              @if (v.status === 'DRAFT' && canApprove) {
                <button
                  type="button"
                  (click)="confirming.set(v)"
                  [attr.aria-label]="'Activate ' + v.name"
                >
                  Activate
                </button>
              }
            </td>
          </tr>
        } @empty {
          <tr>
            <td colspan="5">No taxonomy versions.</td>
          </tr>
        }
      </tbody>
    </table>
    @if (confirming(); as c) {
      <div role="alertdialog" aria-labelledby="confirm-title">
        <p id="confirm-title">
          Activate version #{{ c.id }} ({{ c.name }})? It replaces the current ACTIVE version, which
          becomes read-only and retired.
        </p>
        <button type="button" (click)="activate(c)">Confirm activation</button>
        <button type="button" (click)="confirming.set(null)">Cancel</button>
      </div>
    }

    <form [formGroup]="cloneForm" (ngSubmit)="clone()" novalidate aria-labelledby="clone-title">
      <h2 id="clone-title">Clone the active version into a draft</h2>
      @if (cloneForm.controls.name.touched && cloneForm.controls.name.invalid) {
        <p role="alert" id="clone-error">A name of 1 to 100 characters is required.</p>
      }
      <p>
        <label for="clone-name">Draft name</label>
        <input
          id="clone-name"
          formControlName="name"
          maxlength="100"
          aria-describedby="clone-error"
          [attr.aria-invalid]="cloneForm.controls.name.touched && cloneForm.controls.name.invalid"
        />
      </p>
      <button type="submit" [disabled]="ld.loading()">Clone</button>
    </form>

    <form
      [formGroup]="importForm"
      (ngSubmit)="importFile(file)"
      novalidate
      aria-labelledby="import-title"
    >
      <h2 id="import-title">Import a draft from Excel</h2>
      @if (importBad()) {
        <p role="alert" id="import-error">
          A draft name of 1 to 100 characters and an .xlsx file are required.
        </p>
      }
      <p>
        <label for="import-name">Draft name</label>
        <input
          id="import-name"
          formControlName="name"
          maxlength="100"
          aria-describedby="import-error"
        />
      </p>
      <p>
        <label for="import-file">Workbook (.xlsx)</label>
        <input id="import-file" type="file" accept=".xlsx" #file aria-describedby="import-error" />
      </p>
      <button type="submit" [disabled]="ld.loading()">Import</button>
    </form>

    @if (tree(); as t) {
      <h2>Version #{{ t.version.id }}: {{ t.version.name }} ({{ t.version.status }})</h2>
      @if (t.version.status !== 'DRAFT') {
        <p>
          This version is {{ t.version.status }} and read-only. Clone the active version to make a
          draft.
        </p>
      }
      <app-taxonomy-editor
        [spec]="specs[0]"
        [rows]="t.model.technologies"
        [versionId]="t.version.id"
        [editable]="t.version.status === 'DRAFT'"
        [ld]="ld"
        (changed)="open(t.version)"
      />
      <app-taxonomy-editor
        [spec]="specs[1]"
        [rows]="t.model.competencies"
        [versionId]="t.version.id"
        [editable]="t.version.status === 'DRAFT'"
        [ld]="ld"
        (changed)="open(t.version)"
      />
      <app-taxonomy-editor
        [spec]="specs[2]"
        [rows]="t.model.indicators"
        [versionId]="t.version.id"
        [editable]="t.version.status === 'DRAFT'"
        [ld]="ld"
        (changed)="open(t.version)"
      />
      <app-taxonomy-editor
        [spec]="specs[3]"
        [rows]="t.model.roleTargets"
        [versionId]="t.version.id"
        [editable]="t.version.status === 'DRAFT'"
        [ld]="ld"
        (changed)="open(t.version)"
      />
    }

    <h2>Emerging-skill candidates</h2>
    <table>
      <caption>
        Proposed candidates (not scored until approved)
      </caption>
      <thead>
        <tr>
          <th scope="col">Technology</th>
          <th scope="col">Code</th>
          <th scope="col">Name</th>
          <th scope="col">Rationale</th>
          <th scope="col">Evidence</th>
          @if (canApprove) {
            <th scope="col">Actions</th>
          }
        </tr>
      </thead>
      <tbody>
        @for (c of candidates(); track c.id) {
          <tr>
            <td>{{ c.technologyCode }}</td>
            <td>{{ c.code }}</td>
            <td>{{ c.name }}</td>
            <td>{{ c.rationale ?? 'none' }}</td>
            <td>{{ c.evidenceCount }}</td>
            @if (canApprove) {
              <td>
                <button
                  type="button"
                  [disabled]="!draft.value || ld.loading()"
                  (click)="approve(c)"
                  [attr.aria-label]="'Approve ' + c.name"
                >
                  Approve
                </button>
                <button
                  type="button"
                  [disabled]="ld.loading()"
                  (click)="reject(c)"
                  [attr.aria-label]="'Reject ' + c.name"
                >
                  Reject
                </button>
              </td>
            }
          </tr>
        } @empty {
          <tr>
            <td [attr.colspan]="canApprove ? 6 : 5">No proposed candidates.</td>
          </tr>
        }
      </tbody>
    </table>
    @if (canApprove) {
      <p>
        <label for="cand-draft">Add approved candidates to draft version</label>
        <select id="cand-draft" [formControl]="draft">
          <option value="">Select a draft version</option>
          @for (v of drafts(); track v.id) {
            <option [value]="v.id">#{{ v.id }} {{ v.name }}</option>
          }
        </select>
      </p>
    }
  `,
})
export class TaxonomyPage {
  protected readonly ld = new Loader();
  protected readonly canApprove = inject(SessionService).can(['APPROVE_METHODOLOGY']);
  protected readonly specs = [TECH, COMP, IND, TARGET];
  protected readonly versions = signal<Version[]>([]);
  protected readonly candidates = signal<Candidate[]>([]);
  protected readonly tree = signal<Tree | null>(null);
  protected readonly confirming = signal<Version | null>(null);
  protected readonly message = signal('');
  protected readonly rejected = signal<Rejected[]>([]);
  private readonly fb = inject(FormBuilder).nonNullable;
  protected readonly cloneForm = this.fb.group({ name: this.fb.control('', VERSION_NAME) });
  protected readonly importForm = this.fb.group({ name: this.fb.control('', VERSION_NAME) });
  protected readonly importBad = signal(false);
  protected readonly draft = this.fb.control('');

  constructor() {
    void this.ld.run(() => this.load());
  }

  protected drafts() {
    return this.versions().filter((v) => v.status === 'DRAFT');
  }

  private async load() {
    this.versions.set(await this.ld.get<Version[]>(BASE));
    const open = this.tree();
    if (open) this.tree.set(await this.ld.get<Tree>(`${BASE}/${open.version.id}`));
    this.candidates.set(
      await this.ld.get<Candidate[]>('/api/v1/taxonomy/candidates', { status: 'PROPOSED' }),
    );
  }

  // A change the server accepted: say so and refresh the lists (and the open version).
  // approval: activation and candidate decisions, where an approver's 403 is a four-eyes refusal with a reason.
  private act(work: () => Promise<unknown>, done: string, failure: string, approval = false) {
    this.message.set('');
    this.rejected.set([]);
    return this.ld.run(
      async () => {
        await work();
        this.message.set(done);
        await this.load();
      },
      failure,
      approval && this.canApprove,
    );
  }

  protected open(v: Version) {
    return this.ld.run(async () => this.tree.set(await this.ld.get<Tree>(`${BASE}/${v.id}`)));
  }

  protected async download(v: Version) {
    await this.ld.run(async () => {
      const a = document.createElement('a');
      a.href = URL.createObjectURL(await this.ld.blob(`${BASE}/${v.id}/export`));
      a.download = `taxonomy-${v.id}.xlsx`;
      a.click();
      URL.revokeObjectURL(a.href);
    }, 'The export failed. Try again.');
  }

  protected activate(v: Version) {
    this.confirming.set(null);
    return this.act(
      () => this.ld.write('POST', `${BASE}/${v.id}/activate`),
      `Version #${v.id} is now ACTIVE.`,
      'The version could not be activated. A draft needs at least one indicator, and you cannot activate a draft you created.',
      true,
    );
  }

  protected clone() {
    this.cloneForm.markAllAsTouched();
    if (this.cloneForm.invalid) return Promise.resolve();
    const { name } = this.cloneForm.getRawValue();
    return this.act(
      async () => {
        await this.ld.write('POST', `${BASE}/clone`, { name });
        this.cloneForm.reset();
      },
      `Draft "${name}" created from the active version.`,
      'The clone was not accepted. Check the name and that an active version exists.',
    );
  }

  protected importFile(input: HTMLInputElement) {
    const f = input.files!.item(0);
    this.importBad.set(this.importForm.invalid || !f);
    if (this.importBad()) return Promise.resolve();
    const { name } = this.importForm.getRawValue();
    const body = new FormData();
    body.set('name', name);
    body.set('file', f!);
    return this.act(
      async () => {
        try {
          await this.ld.write('POST', `${BASE}/import`, body);
        } catch (e) {
          this.rejected.set((e as { error: { errors?: Rejected[] } | null }).error?.errors ?? []);
          throw e;
        }
        this.importForm.reset();
        input.value = '';
      },
      `Draft "${name}" imported.`,
      'The import was not accepted. Check the name and the file.',
    );
  }

  protected approve(c: Candidate) {
    return this.act(
      () =>
        this.ld.write('POST', `/api/v1/taxonomy/candidates/${c.id}/approve`, {
          draftVersionId: Number(this.draft.value),
        }),
      `Candidate ${c.name} approved into draft #${this.draft.value}.`,
      'The candidate could not be approved. Check the draft version and that you did not propose it yourself.',
      true,
    );
  }

  protected reject(c: Candidate) {
    return this.act(
      () => this.ld.write('POST', `/api/v1/taxonomy/candidates/${c.id}/reject`),
      `Candidate ${c.name} rejected.`,
      'The candidate could not be rejected.',
      true,
    );
  }
}
