# Progress ledger (append-only; newest at bottom)

- 2026-11-30 | KICKOFF | User approved development kickoff. All pre-kickoff items closed (see PENDING_ITEMS_RESOLUTION.md §11–12).
- 2026-11-30 | T01 | RUNNING (lead) | Root pom with 100%/100% gates, task graph (41 nodes), CLAUDE.md, Ponytail vendored, CI, gate.sh, spec sources. taskctl delegated to agent-c.
- 2026-11-30 | T01 | DONE | gate PASS f6adf0d (taskctl: 157/157 mutants, 100% line/branch). T02b -> EXTERNAL_WAIT. T02a claimed by agent-a.
- 2026-11-30 | T02a | DONE | 62 fixtures (source-backed/derived/assumed flagged), capability matrix, env-check scripts. T03 claimed by agent-a.
- 2026-11-30 | T03 | DONE | gate PASS 874bfb5. data model (all groups, owners), V1 foundation, threat model. Added T31 (Angular shell) -> T06. T04 claimed agent-a, T31 claimed agent-b.
- 2026-11-30 | R0 | DONE | re-review PASS_WITH_FIXES; Sev2 fixed by lead; Sev3 -> T32. T04, T31 DONE (gate PASS 2d5f6b8). T05 agent-a, T12 agent-c, T32 agent-c2 claimed.
- 2026-11-30 | T12 | TESTING | task engine done (clean-copy gate PASS); combined gate after T05. NEW_TASK: T33 oracle-it for smg-app (blocks T30); data-model T12 note added by lead.
- 2026-11-30 | T05,T12,T32 | DONE | gate PASS 3e810be. Added T34 (auto-unlock), T35 (Angular sign-in). Claimed T06 agent-a, T13 agent-c, T35 agent-b.
- 2026-11-30 | T06,T13,T17,T35 | DONE | gate PASS 6e6730d (447+184 mutants). T34 merged (gate pending). Claimed T07 agent-a, T08 agent-a2 (worktrees), R1 reviewer. T17 NEW_TASK (prod qwen config) folded into T29.
- 2026-11-30 | T34 | DONE | gate PASS b21823e. R1 PASS_WITH_FIXES (Sev2 1, Sev3 5): fixes R1-fix-a (agent-a3, backend) and R1-fix-b (agent-b, frontend) in worktrees.
- 2026-11-30 | T07 | TESTING | merged (worktree gate PASS). NEW: T37 CR-04 git fetch (blocks T19), T38 scope settings API+UI (blocks T11). Task-type dispatcher folded into T14 scope.
- 2026-12-01 | RECOVERY | container restart: worktrees T08/T14/T20 intact (patches also pushed); interrupted T07/R1/T36 gate re-run; agents re-briefed to continue.
- 2026-12-01 | T07,R1,T36 | DONE | gate PASS e3d2560 (656+184 mutants). Phase P1 review closed.
- 2026-12-01 | RECOVERY 2 | second container restart. Worktree WIP committed locally (T08, T20; T14 had committed). PIT threads=2; agents iterate with package-scoped PIT; ≤2 concurrent full builds.
- 2026-12-01 | T20 | TESTING | merged. Sev4 note for R5: TaxonomyExcel private-ctor reflection test (prefer simplification).
- 2026-12-01 | T08 | DONE | gate PASS b739057 (1072 mutants). T38 merged (gate pending). T10 claimed agent-a (critical path).
- 2026-12-01 | T38 | DONE | gate PASS 10272f7 (1090 mutants). Note for R2: scope lists capped at 190 chars to fit audit.
- 2026-12-01 | T10 | TESTING | merged. NEW: T39 pipeline user (blocks T11). Collection->attribution wiring folded into T11.
