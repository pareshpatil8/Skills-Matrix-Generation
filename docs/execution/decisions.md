# Decision log (append-only)

Binding pre-kickoff decisions: see PENDING_ITEMS_RESOLUTION.md §1, §11, §12.

- 2026-11-30 | DEC-001 | Versions pinned at T01: Spring Boot 4.2.0, JaCoCo 0.8.16, PIT 1.30.2 (+junit5 plugin 1.2.3, verified with JUnit 6.1.3), Angular 22.3.x, Node 22.
- 2026-11-30 | DEC-002 | Single integration branch `claude/happy-turing-7gk9jv` (cloud push policy). Agents may use local worktrees; lead merges and pushes.
- 2026-11-30 | DEC-003 | taskctl is written in Java under the same gates (U-06a). Shell wrappers (`scripts/*.sh`) are kept trivial and contain no business logic.
- 2026-11-30 | DEC-004 | CI runs on GitHub Actions (repository host). GitLab is an assessed source system, not the CI host.
- 2026-11-30 | DEC-005 | Server-side sessions use the Spring Session JDBC schema (SPRING_SESSION tables in V1). Owner T05.
- 2026-11-30 | DEC-006 | audit_event append-only is enforced by Oracle grants (app user has INSERT/SELECT only) and by the application exposing no update/delete path. T05 must include a test proving AuditService has no update/delete operation (moved from the T03 placeholder).
- 2026-11-30 | DEC-007 | New task T31 (P1): Angular shell + frontend gate, parallel to T04 (deps T01). T06 now also depends on T31.
- 2026-11-30 | DEC-008 | R0 re-review Sev3 tracked as T32 (P0), blocks T30. Flyway migrations frozen after R0 fixes. gate.sh: MAVEN_SKIP_RC=1 + forced gate thresholds; multi-task single run.
- 2026-11-30 | DEC-009 | Frontend gate adds tsc type-check (app + spec) before Vitest/Stryker (gap found by agent-b in T35). UI-16 accessible with MANAGE_USERS or VIEW_AUDIT.
- 2026-11-30 | DEC-010 | Agents verify in private rsync copies (shared target/ race seen in T13). T23 must add FK run_control.run_id -> assessment_run (T13 request).
- 2026-12-01 | DEC-011 | Accepted R1-fix-a extension: source create/alias change also require the secret. Deployment (T29): set server.forward-headers-strategy behind reverse proxy (per-IP throttle). T17 prod qwen config also in T29.
- 2026-12-01 | DEC-012 | Single evidence lineage: Sonar evidence goes into source_object/source_object_version (V9 generalises project_id -> exactly-one of gitlab project / sonar link). Sonar cursor stays separate (Oracle vs H2 composite-unique NULL semantics differ). T07 lesson: shared tables must follow the design's generic shape.
- 2026-12-01 | DEC-013 | R5 Sev1: V18 put TIMESTAMP WITH TIME ZONE as_of in UNIQUE keys (ORA-02329; binding convention data-model.md:10 violated). V18 is amended in place (never ran on Oracle; cannot be repaired by a later migration; no deployed DB; precedent R0 edited V1): as_of becomes TIMESTAMP holding UTC. A smg-db test now scans every migration and fails on TSTZ in any UNIQUE/PK. After first production deployment, migrations are strictly immutable.
