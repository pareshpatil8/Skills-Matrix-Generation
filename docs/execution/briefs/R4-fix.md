# Brief R4-fix: Fix R4 findings (owner: agent-a)
Work ONLY in worktree `.worktrees/R4-fix`. Ponytail `full`. Gate 100%/100%: package-scoped PIT while iterating. Do NOT run the full `mvn verify` (the lead gates). Read `docs/execution/reports/R4.md` (the findings, with file:line) and only the code it cites. No new migration unless a fix needs a uq; if it does, use **V19** (T21 holds V18).

Fix, each with a test that fails before the fix:
- **Sev2 #1:** spans must contain at least one added (`+`) line. Typed validators and corroboration see only added lines; context lines never earn credit.
- **Sev2 #2:** when `git_diff` (T37) is present for a version, `ChangeSet`/`Part` split it per file and use it instead of the truncated `changes[].diff`. The truncated files are then no longer filtered out.
- **Sev2 #3:** if the primary is unavailable and there is no router or fallback, the task defers (`engine.defer`, RETRY_WAIT with a reason) and does not burn the retry budget.
- **#4:** strip line and block comments, and string literals, before the typed validators match (Java, TS/JS, properties/yaml comments).
- **#5:** `NO_SLOT` is contention, not an outage: retry or wait locally, never route to the fallback, and never fail terminally because of it.
- **#6:** a uq on `quarantined_finding` (attempt id plus finding fingerprint), plus a duplicate-safe insert. Re-dispatch must not duplicate rows.
- **#9:** loopback check: parse the host as a literal IP and use `InetAddress.isLoopbackAddress`; `localhost` stays allowed; never resolve DNS.
- **#10:**
  - Git fetch: bound the transfer size during the fetch (watch the dir size while waiting, and kill git when over the cap).
  - Keep stderr out of the stored diff.
  - `GIT_DIFF` coverage per MR, not per project (or record it per object version).
- **#11:** scope `EvidenceAnalysisTask.submit` to the parts of the run's own extraction.
- **#12:** a contribution link with an `ambiguity_reason` does not satisfy `AttributionCheck` (→ quarantine).

Out of scope: #7 and #8 (moved to T40).

Done when the package tests and package PIT are 100%, the smg-app tests pass, and the work is committed on `task/R4-fix`. Report: `docs/execution/reports/R4-fix.md` (≤250 words, with the real sha). Reply ≤150 words.
