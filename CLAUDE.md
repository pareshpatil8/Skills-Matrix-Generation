# Skill Matrix Generator (SMG): standing rules for every session and agent

Product: on-prem, management-only developer competency assessment from GitLab + SonarQube evidence.
Spec sources: `docs/spec/PRD_v2.md`, `docs/spec/DRD_v2.md` (search them with `grep`/`rg`; never read them whole).
Binding decisions: `docs/execution/PENDING_ITEMS_RESOLUTION.md` §1, §11, §12. Plan: `docs/execution/AGENT_LEAD_EXECUTION_PLAN.md`.

## Stack (binding)
Java 21 · Spring Boot 4.2 (modular monolith) · Caffeine in-process cache · Angular 22 (latest stable) · H2 (Oracle mode) for dev and all tests · Oracle 19c for production · Flyway · Qwen over HTTPS (or HTTP only with `smg.ai.qwen.allow-plaintext-http=true`) · deploy to Windows 11 and OpenShift.

## Quality gate: mandatory for EVERY author (lead, agents, humans), no exemptions
- Java: JaCoCo 100% line + 100% branch, PIT 100% mutation + 100% test strength (PIT DEFAULTS mutator set). Enforced by root `pom.xml`; a module with code but no executed tests fails. Never lower or bypass `gate.*`.
- Angular: Vitest 100% (lines/branches/functions/statements) + Stryker 100% mutation.
- PIT line coverage counts a private utility constructor that JaCoCo ignores: write static-only helpers as package-private `interface`s, not classes with a private constructor.
- Only machine-generated sources may be excluded from measurement. An equivalent mutant is fixed by simplifying code, not by exclusion.
- A task is DONE only when `scripts/gate.sh <task>` wrote `docs/execution/reports/<task>-gate.txt` = `GATE PASS <sha>`.

## Ponytail (all agents, level full)
Apply `.claude/skills/ponytail/SKILL.md` at level `full` in every session and every subagent.
- Ponytail never cuts: validation at trust boundaries, security, error handling, DB integrity, audit, accessibility, observability, tests, or the gates above.
- Reviewers: Ponytail shapes their *output* (concise findings, minimal fixes). It never reduces review depth, security checks or PRD/DRD traceability.

## Task protocol
- Task graph: `docs/execution/task-graph.yaml`. **Only the lead edits it**, via `scripts/taskctl` (validate, next, critical-path, claim (requires `--base <sha>`), heartbeat, status, complete (sha must strictly descend from base and match the gate log's LOG-SHA256), link, add-child, recover, report).
- Agents work only from their brief (`docs/execution/briefs/<task>.md`) and write only their report (`docs/execution/reports/<task>.md`).
- Unplanned work: add `NEW_TASK_REQUEST` (reason, proposed parent, deps, blocking impact, acceptance evidence, effort) to the report and stop that part. Never expand scope silently.
- Agent progress report format (≤250 words): Task / Parent / Status / Progress % / Commit / Tests / Acceptance x/y / Blockers / New task requests / Next action / Last update.
- The lead verifies every claim against git and the gate result before changing status.

## Git
- Integration branch: `claude/happy-turing-7gk9jv` (push only here). Commit messages: `T<nn>: <summary>` or `dag: <change>`.
- Commit and push after every meaningful unit. The container is ephemeral; unpushed work is lost.
- Agents work in their own worktree `.worktrees/<task>` (created by the lead with `scripts/wt.sh new <task> <base>`), never in the integration tree. The lead backs up WIP with `scripts/wt.sh snapshot` (pushed patches in `docs/execution/wip/`), merges finished work with `scripts/wt.sh merge <task>`, and recovers with `scripts/wt.sh restore <task> <base>`.
- Flyway migrations are immutable once committed (V1 was last edited by R0 fixes). Changes go in a new V<n> migration.

## Recovery procedure (run at every session start or scheduled resume)
1. Read this file and the last 30 lines of `docs/execution/progress.md`.
2. `git status`; commit any stray work as `wip(<task>): recovered`, then push.
3. `scripts/taskctl recover`, then `scripts/taskctl report`.
4. For each RECOVERING task: `scripts/wt.sh restore <task> <base_commit>` if its worktree is gone, run its focused tests, then re-brief an agent from brief + report + commit range. If a task fails recovery twice, mark it FAILED and notify the user.
5. `scripts/taskctl next` and continue the critical path. Do not ask the user unless a gate or decision is needed.

## Token discipline (subscription billing)
- Read only the brief and the files it names. Search with `grep`/`rg` before opening files, and open file ranges, not whole files.
- Full `mvn verify` from agents runs in a private copy, not the shared tree (shared `target/` corrupts concurrent builds): `rm -rf /tmp/<agent> && mkdir /tmp/<agent> && tar --exclude=target --exclude=node_modules --exclude=.worktrees -cf - . | tar -xf - -C /tmp/<agent> && cd /tmp/<agent> && mvn -q -B verify` (`rsync` is not installed). Agents in a worktree may verify in the worktree itself. Edit only in the shared tree or your worktree.
- Host has 4 cores: while iterating, run PIT only on your package (`mvn -q -B verify -DtargetClasses=com.smg.<pkg>.*` in your module) and the full `mvn verify` once at the end. Never leave background builds running.
- Bound tool output (`| tail -40`). Keep logs and diffs in files, not chat.
- Reports ≤250 words. No speculative abstractions. No duplicate docs.
- Models: haiku for mechanical work, sonnet for normal implementation, opus for lead, hard tasks and reviews.
