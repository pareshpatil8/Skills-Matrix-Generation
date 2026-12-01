# Webhook verification report (T09-ENV)

Date (UTC): ____  Environment: ____  SMG version/sha: ____  GitLab version: ____  Tester: ____
Source endpoint id: ____  Test project: ____  Webhook URL (host only): ____

| Check | Result (PASS / FAIL / SKIP) | Detail / evidence |
|---|---|---|
| Plain HTTP refused (403) | | |
| Wrong and missing token answered 401 | | |
| PUSH received and processed | | |
| MERGE_REQUEST received and processed | | |
| NOTE received and processed | | |
| PIPELINE received and processed | | |
| JOB / TAG_PUSH / SYSTEM received (optional) | | |
| Resend from GitLab deduplicated (200, no new row) | | |
| Processed push appears in the next delta sync (manual) | | |
| Acknowledgement latency p95 under 1 s (GitLab "Recent events" response time) | | |
| Firewall path GitLab to SMG over HTTPS works | | |

Attach: `env-results/webhooks-report.md`, simulator output, `webhook-events` listing (no secrets).
Verdict: PASS / FAIL.  Open issues: ____
