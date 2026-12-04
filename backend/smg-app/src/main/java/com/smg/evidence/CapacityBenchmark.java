package com.smg.evidence;

import static com.smg.evidence.EvidenceAnalysisTask.PROMPT_VERSION;
import static com.smg.evidence.EvidenceAnalysisTask.SCHEMA_VERSION;

import com.smg.ai.FallbackBenchmark;
import com.smg.ai.PrimaryUnavailable;
import com.smg.ai.QwenException;
import com.smg.ai.QwenService;
import com.smg.evidence.Budget.Unit;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import com.smg.orchestration.TaskHandler;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * PR-F051 capacity benchmark. Sends a size-stratified sample of the stored AI_ELIGIBLE parts of the newest extractor
 * version through the normal analysis path (same prompt, T52 context-budget split, QwenService retries, breaker and
 * global slots) with as many calls in flight as the primary allows (T51), and stores the report as the task result.
 * Replies are not validated or stored: the benchmark produces no evidence. The projection assumes the measured
 * throughput holds for every AI_ELIGIBLE part of that version.
 */
@Component
@ConditionalOnProperty(prefix = "smg.ai.qwen", name = "base-url")
public class CapacityBenchmark implements TaskHandler {
  public static final String TASK_TYPE = "CAPACITY_BENCHMARK";

  /** Deterministic gating of the newest extractor version: filterRate is the share of parts not sent to AI. */
  record Population(long mergeRequests, long parts, long aiEligibleParts, double filterRate) {}

  /** Nearest-rank percentiles of the succeeded attempts' HTTP latency. */
  record Latency(long p50, long p90, long p99, long max) {}

  /** latencyMs is null when no attempt succeeded. */
  record BenchmarkReport(String extractorVersion, long modelConfigId, int concurrency, Population population, int sampledParts,
      int requests, int failedRequests, Map<String, Integer> errors, int attempts, int retries, Latency latencyMs,
      long promptTokens, long completionTokens, long wallMs, double projectedBaselineHours) {}

  private record Attempt(String status, long latencyMs, long promptTokens, long completionTokens, String requestId) {}

  static final JsonMapper JSON = JsonMapper.builder().build();

  private final JdbcClient jdbc;
  private final TaskEngine engine;
  private final QwenService primary;
  private final EvidenceAnalysisTask analysis;
  private final Clock clock;

  CapacityBenchmark(JdbcClient jdbc, TaskEngine engine, QwenService primary, EvidenceAnalysisTask analysis,
      Clock clock) {
    this.jdbc = jdbc;
    this.engine = engine;
    this.primary = primary;
    this.analysis = analysis;
    this.clock = clock;
  }

  /** Queues one benchmark of up to {@code sampleSize} parts; returns its task id. */
  public long submit(int sampleSize) {
    return engine.create("capacity-benchmark:" + sampleSize + ":" + UUID.randomUUID(), TASK_TYPE, 0, Set.of());
  }

  @Override
  public String taskType() {
    return TASK_TYPE;
  }

  @Override
  public void run(Lease lease) {
    int sampleSize = Integer.parseInt(lease.fingerprint().split(":")[1]);
    engine.start(lease);
    String version = jdbc.sql("SELECT extractor_version FROM extraction_result ORDER BY id DESC FETCH FIRST 1 ROWS ONLY")
        .query(String.class).optional().orElse("");
    List<Long> eligible = jdbc.sql("SELECT id FROM extraction_result WHERE extractor_version = ? "
        + "AND decision = 'AI_ELIGIBLE' ORDER BY est_prompt_tokens, id").param(version).query(Long.class).list();
    if (eligible.isEmpty()) {
      engine.fail(lease, "no AI_ELIGIBLE extraction parts to benchmark", false);
      return;
    }
    long config = primary.modelConfigId(PROMPT_VERSION, SCHEMA_VERSION);
    int concurrency = primary.concurrency();
    long lastAttempt = jdbc.sql("SELECT COALESCE(MAX(id), 0) FROM task_attempt").query(Long.class).single();
    List<Long> sample = sample(eligible, sampleSize);
    AtomicInteger requests = new AtomicInteger();
    Map<String, Integer> errors = new ConcurrentHashMap<>();
    Instant start = clock.instant();
    try (ExecutorService pool = Executors.newFixedThreadPool(concurrency)) {
      sample.stream().map(id -> CompletableFuture.runAsync(() -> {
        send(lease.taskId(), config, id, requests, errors);
        engine.heartbeat(lease);
      }, pool)).toList().forEach(CompletableFuture::join);
    }
    long wallMs = Duration.between(start, clock.instant()).toMillis();
    List<Attempt> attempts = jdbc.sql("SELECT status, latency_ms, COALESCE(prompt_tokens, 0), "
        + "COALESCE(completion_tokens, 0), request_id FROM task_attempt WHERE task_id = ? AND id > ? ORDER BY id")
        .params(lease.taskId(), lastAttempt).query((rs, n) -> new Attempt(rs.getString(1), rs.getLong(2),
            rs.getLong(3), rs.getLong(4), rs.getString(5))).list();
    List<Long> latencies = attempts.stream().filter(a -> a.status().equals("SUCCEEDED")).map(Attempt::latencyMs)
        .sorted().toList();
    long[] counts = jdbc.sql("SELECT COUNT(DISTINCT object_version_id), COUNT(*) FROM extraction_result "
        + "WHERE extractor_version = ?").param(version).query((rs, n) -> new long[] {rs.getLong(1), rs.getLong(2)})
        .single();
    BenchmarkReport report = new BenchmarkReport(version, config, concurrency,
        new Population(counts[0], counts[1], eligible.size(), (counts[1] - eligible.size()) / (double) counts[1]),
        sample.size(), requests.get(), errors.values().stream().mapToInt(Integer::intValue).sum(), new TreeMap<>(errors),
        attempts.size(), attempts.size() - (int) attempts.stream().map(Attempt::requestId).distinct().count(),
        latencies.isEmpty() ? null : new Latency(FallbackBenchmark.percentile(latencies, 50),
            FallbackBenchmark.percentile(latencies, 90), FallbackBenchmark.percentile(latencies, 99),
            latencies.getLast()),
        attempts.stream().mapToLong(Attempt::promptTokens).sum(),
        attempts.stream().mapToLong(Attempt::completionTokens).sum(), wallMs,
        eligible.size() * (double) wallMs / sample.size() / Duration.ofHours(1).toMillis());
    engine.beginValidation(lease);
    engine.complete(lease, JSON.writeValueAsString(report));
  }

  /** Every request of one part, as the ANALYZE task would send them; a failed request is counted by its kind. */
  private void send(long taskId, long config, long resultId, AtomicInteger requests, Map<String, Integer> errors) {
    Part part = Part.load(jdbc, resultId);
    String header = analysis.header(part);
    for (List<Unit> slice : analysis.plan(part, header).slices()) {
      requests.incrementAndGet();
      try {
        primary.chat(taskId, config, EvidenceAnalysisTask.prompt(header, slice));
      } catch (PrimaryUnavailable | QwenException e) {
        errors.merge(e instanceof QwenException q ? q.kind().name() : "BREAKER_OPEN", 1, Integer::sum);
      }
    }
  }

  /** min(n, size) parts at evenly spaced ranks of the size-ordered list: one from each of that many equal strata. */
  static List<Long> sample(List<Long> bySize, int n) {
    int k = Math.min(n, bySize.size());
    return IntStream.range(0, k).mapToObj(i -> bySize.get((int) ((2L * i + 1) * bySize.size() / (2L * k)))).toList();
  }
}
