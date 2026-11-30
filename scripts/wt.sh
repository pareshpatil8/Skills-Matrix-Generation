#!/usr/bin/env bash
# Agent worktrees: new <task> <base-sha> | snapshot | merge <task> | restore <task> <base-sha> | drop <task>
# Each agent works in .worktrees/<task> (local branch task/<task>). The integration tree only gets finished work,
# so whole-repo gates never see half-done code. WIP is backed up as pushed patches in docs/execution/wip/.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
mkdir -p .worktrees docs/execution/wip
case "${1:-}" in
  new)      git worktree add -q -b "task/$2" ".worktrees/$2" "$3"; echo "$3" > ".worktrees/$2.base"; echo ".worktrees/$2" ;;
  snapshot) for b in .worktrees/*.base; do [ -e "$b" ] || continue; t=$(basename "$b" .base)
              (cd ".worktrees/$t" && git add -A && git diff --cached --binary "$(cat "../$t.base")") > "docs/execution/wip/$t.patch"
            done; echo "wip patches updated" ;;
  merge)    (cd ".worktrees/$2" && git add -A && { git diff --cached --quiet || git commit -q -m "$2: work"; })
            git merge --squash -q "task/$2"; echo "task/$2 staged on integration branch" ;;
  restore)  git worktree add -q -b "task/$2" ".worktrees/$2" "$3"; echo "$3" > ".worktrees/$2.base"
            (cd ".worktrees/$2" && git apply --index "../../docs/execution/wip/$2.patch"); echo "restored $2" ;;
  drop)     git worktree remove --force ".worktrees/$2"; git branch -q -D "task/$2"; rm -f ".worktrees/$2.base" "docs/execution/wip/$2.patch"; echo "dropped $2" ;;
  *) echo "usage: wt.sh new <task> <base>|snapshot|merge <task>|restore <task> <base>|drop <task>"; exit 1 ;;
esac
