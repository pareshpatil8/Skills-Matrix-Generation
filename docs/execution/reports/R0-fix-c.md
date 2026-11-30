# R0-fix-c report
Task: R0-fix-c / Parent: R0 / Status: DONE (uncommitted) / Tests: `mvn -q -B verify` exit 0 (100% JaCoCo, PIT 100%/100%); `scripts/taskctl validate` OK.

- `complete`: now requires in-progress status, satisfied deps, `GATE PASS <sha>`, `<task>-gate.log` with BUILD SUCCESS, commit exists, ancestor of HEAD, and `base_commit` ancestor of sha. `Git.isAncestor` added (`merge-base --is-ancestor`).
- `status`: READY needs satisfied deps; RUNNING/TESTING/FIXING need an owner and refresh the lease.
- `Graph.save`: temp file in same dir + ATOMIC_MOVE/REPLACE_EXISTING; temp removed on failure.
- New `link <task> <dep>`; `CLAUDE.md` command list updated.
- Fixed on the way: an all-digit `base_commit` parses as a YAML int; now read via `Objects.toString`.

Note: CI on the pushed sha is the independent check of gate results; the gate files remain agent-writable text.
