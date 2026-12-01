Task: R4-fix (fixes for R4 review) / Parent: P4 / Status: READY FOR GATE / Progress: 100%
Commit: b6ddb34 (task/R4-fix). Written by the lead from the agent's hand-back and verified against git.
Tests: smg-app test phase 764/764 green at ffd5a96. A JaCoCo branch gap in GitFetchDiffTask was fixed in 20210ad. GitDiffFetcherTest 19/19 at b6ddb34. Full PIT not yet run: the lead gate decides.
Acceptance (R4 findings):
- Fixed, each with a test: #1 (span needs an added line; validators see added lines only), #2 (GitDiffSplit used by ChangeSet/Part), #3/#5 (outage and NO_SLOT defer, never the fallback, no retry burn), #4 (comments stripped; strings stripped for KAFKA/UNIT_TEST), #6 (V19 uq on quarantined_finding), #9 (literal-IP loopback), #10 (size watched during fetch, stderr discarded, per-object coverage), #11 (submit scoped to the run), #12 (ambiguous links rejected).
- Moved to T40: #7, #8.
Versions: extractor RULES_VERSION and Validator.VERSION are 1.1.0, so earlier results are never reused (inv. 7).
Limits: #11 a retried extraction run does not re-submit parts extracted before a crash. #10 git paths with tab, quote or backslash stay quoted.
Lead change: the tests that used `sh` were replaced with JVM single-file scripts so the suite runs on Windows.
New task requests: none.
