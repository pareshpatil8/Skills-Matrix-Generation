Task: R2 re-review · HEAD 28340a3 · Verdict: **PASS_WITH_FIXES** (13/13 fixed; 2 new: Sev2 x1, Sev3 x1)
Focused tests green: SonarIngest, SonarCollectTask, GitLabCollector, Webhook{Api,Drain,Limiter}, Evidence (127 tests).

1 Fixed: RunService.java:87,108, RefreshService.java:56, WebhookDrain.java:79, DeltaScheduler.java:70; EvidenceSliceTest:183.
2 Fixed: GitLabCollector.java:318-321, store once per SHA :234; GitLabCollectorTest:264.
3 Fixed: SonarCollector.java:216 (overlap, mark never moves back).
4 Fixed in code: WebhookLimiter.java:44,64, checked before secret lookup (WebhookReceiver.java:72). Can be bypassed, see N1.
5 Fixed: EvidenceController.java:69,135 (chunks of 500), LEFT JOINs :108; EvidenceTest:118.
6 Fixed: SourceService.java:41,147-154.
7 Fixed, with N2: SonarClient.java:56-67 (429), SonarCollector.java:123,162.
8 Fixed: SonarLinks.java:51-62, V25 uq_sonar_link_project; SonarCollectTaskTest:99.
9 Fixed: V25 drops payload_json; T42 RevisionPayload cap (GATE PASS b7e81ee).
10 Fixed: V25 UNIQUE(endpoint_id, idempotency_key); WebhookApiTest:241.
11, 12 Fixed: clock injected (SonarStore.java:31); Attribution.java:104. 13 Fixed: runbooks/webhooks.md:37.
V25 has not changed since b97ce71. Its DDL is Oracle-valid.

New findings
- N1 Sev2: application-prod.yml:26 turns on forwarded headers for every prod deployment. The default Windows setup (smg.env.example:36-41) serves TLS directly with no proxy, so any client can forge X-Forwarded-For and X-Forwarded-Proto. That bypasses the per-IP webhook cap and bad-token audit dedup (#4), the login throttle and the https-only webhook check. Fix: set `SERVER_FORWARD_HEADERS_STRATEGY=none` in the direct-TLS block, or default to none and enable it only in the OpenShift manifests.
- N2 Sev3: the MISSING flag flips back. After a full revocation every coverage row is FAILED, so `collectedBefore` (SonarStore.java:37) is false on the next run. 401/403 then become UNAVAILABLE and persist resets the link to ACTIVE (:98-99). Fix: treat a link already MISSING as "worked", and add a test with a second fully denied collect.
