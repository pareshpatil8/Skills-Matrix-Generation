# Qwen capacity benchmark (PR-F051, post-install)

Run once after installation, against the real Qwen, before the first full (baseline) assessment, and again after changing the Qwen model, server or AI configuration. CI tests it only against the Qwen stub (`CapacityBenchmarkTest`), so no real figures exist until you run it.

## What it does

A `CAPACITY_BENCHMARK` task takes up to N stored AI_ELIGIBLE extraction parts of the newest extractor version, one from each of N equal strata of the size-ordered list (estimated prompt tokens). It sends every part through the normal analysis path: same prompt, same 235k context-budget split, same retries, breaker and the 2 global API slots, with as many calls in flight as the primary allows. Replies are discarded: it creates no observations, scores or quarantine rows. Each call is logged as a normal `task_attempt` row of the benchmark task.

## Before you run it

- Ingest and extract the configured scope first (an assessment run up to extraction). The benchmark fails with `no AI_ELIGIBLE extraction parts to benchmark` when there is nothing to sample.
- Run it when no assessment is running. Other AI work shares the 2 slots and would distort the numbers. Run one benchmark at a time.
- The sampled MR content is sent to the configured Qwen, as an assessment would send it.
- You need the `MANAGE_AI_CONFIG` permission. N is 1 to 1000. 50 to 200 gives a usable distribution. Duration is about N × p50 latency / 2.

## Run

Use the UI session (or the same cookies with curl: session cookie from `POST /api/v1/auth/login`, `XSRF-TOKEN` cookie echoed as the `X-XSRF-TOKEN` header).

```bash
B=https://smg.example.internal
curl -s -c jar -b jar "$B/api/v1/system/info" >/dev/null           # gets XSRF-TOKEN
X=$(awk '$6=="XSRF-TOKEN"{print $7}' jar)
curl -s -c jar -b jar -H "X-XSRF-TOKEN: $X" -H 'Content-Type: application/json' \
  -d '{"username":"ADMIN","password":"..."}' "$B/api/v1/auth/login" >/dev/null   # use your own admin; do not keep the password in shell history
X=$(awk '$6=="XSRF-TOKEN"{print $7}' jar)
curl -s -b jar -H "X-XSRF-TOKEN: $X" -H 'Content-Type: application/json' \
  -d '{"sampleSize":100}' "$B/api/v1/ai/capacity-benchmarks"        # 202 {"taskId":...}; audited as CAPACITY_BENCHMARK_QUEUED
curl -s -b jar "$B/api/v1/ai/capacity-benchmarks"                    # last 20 runs; report once state is SUCCEEDED
rm jar
```

409 means no primary Qwen is configured (`smg.ai.qwen.base-url`).

## Reading the report

| Field | Meaning |
|---|---|
| `population` | Newest extractor version: distinct MR versions, parts, AI_ELIGIBLE parts, `filterRate` = share of parts not sent to AI (deterministic gating) |
| `sampledParts`, `requests` | Parts sampled; requests sent (a part over the context budget needs several) |
| `failedRequests`, `errors` | Requests that failed after retries, by kind (`HTTP_RETRYABLE`, `TIMEOUT`, `NO_SLOT`, `BREAKER_OPEN`, `CONTEXT_LENGTH`, ...) |
| `attempts`, `retries` | HTTP attempts; attempts beyond the first of each request |
| `latencyMs` | p50/p90/p99/max of the successful attempts (nearest rank); null if none succeeded |
| `promptTokens`, `completionTokens` | Totals reported by the server (0 when it reports none) |
| `concurrency`, `wallMs` | Calls in flight; wall time of the whole sample |
| `projectedBaselineHours` | AI_ELIGIBLE parts × wallMs / sampledParts, in hours: AI time of a baseline over all extracted parts |

The projection covers AI analysis only, at the measured throughput. It excludes ingestion, extraction and scoring, and assumes the sample is representative and the 2 slots stay free for the whole baseline.

Keep the JSON with the release evidence. If `failedRequests` is above zero, fix the cause (see `errors` and the Qwen health page) and run it again before you trust the projection.
