package com.smg.evidence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.smg.ai.PrimaryUnavailable;
import com.smg.ai.QwenException;
import com.smg.ai.QwenPropertiesTest;
import com.smg.ai.QwenService;
import com.smg.ai.QwenService.ChatResult;
import com.smg.ai.QwenStub;
import com.smg.evidence.CapacityBenchmark.Latency;
import com.smg.evidence.CapacityBenchmark.Population;
import com.smg.evidence.CapacityBenchmark.BenchmarkReport;
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** PR-F051: stratified sample, normal AI path within the slot limit, and the stored report. */
class CapacityBenchmarkTest {
  final EvidenceDb db = new EvidenceDb();
  final TaskEngine engine = spy(EngineFixture.engine(db.ds, Clock.systemUTC()));
  final Instant t0 = Instant.parse("2026-01-01T00:00:00Z");

  @AfterEach
  void close() {
    db.close();
  }

  /** Newest extractor version x2: three AI_ELIGIBLE parts (estimated 30, 10, 20 tokens) and one SKIP part. */
  void seedNewestVersion() {
    long[] tokens = {30, 10, 20};
    for (int i = 0; i < tokens.length; i++) {
      db.insert("INSERT INTO extraction_result (object_version_id, extractor_version, part_no, part_count, decision, "
          + "est_prompt_tokens, input_fingerprint, facts_json) SELECT object_version_id, 'x2', ?, 4, 'AI_ELIGIBLE', ?, ?, "
          + "facts_json FROM extraction_result WHERE id = ?", i + 1, tokens[i], ("" + i).repeat(64), db.result);
    }
    db.insert("INSERT INTO extraction_result (object_version_id, extractor_version, part_no, part_count, decision, "
        + "skip_reasons, est_prompt_tokens, input_fingerprint, facts_json) VALUES (?, 'x2', 4, 4, 'SKIP', 'DUPLICATE', 0, ?, '{}')", db.version,
        "9".repeat(64));
  }

  CapacityBenchmark benchmark(QwenService primary, Clock clock) {
    EvidenceAnalysisTask analysis = new EvidenceAnalysisTask(db.jdbc, engine, null, primary, Optional.empty(),
        Optional.empty(), db.evidence);
    return new CapacityBenchmark(db.jdbc, engine, primary, analysis, clock);
  }

  Lease claim(CapacityBenchmark b, int sampleSize) {
    long id = b.submit(sampleSize);
    Lease lease = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    assertThat(lease.taskId()).isEqualTo(id);
    return lease;
  }

  String state(long taskId) {
    return db.jdbc.sql("SELECT state || ' ' || COALESCE(last_error, '-') FROM analysis_task WHERE id = ?")
        .param(taskId).query(String.class).single();
  }

  BenchmarkReport report(long taskId) {
    return CapacityBenchmark.JSON.readValue(db.jdbc.sql("SELECT result_json FROM analysis_task WHERE id = ?")
        .param(taskId).query(String.class).single(), BenchmarkReport.class);
  }

  void attempt(long task, String status, long latency, Integer prompt, Integer completion, String requestId) {
    db.jdbc.sql("INSERT INTO task_attempt (task_id, model_config_id, attempt_mode, status, prompt_tokens, "
        + "completion_tokens, latency_ms, request_id, failure_reason, started_at) VALUES (?, ?, 'PRIMARY', ?, ?, ?, ?, ?, ?, "
        + "CURRENT_TIMESTAMP)").params(java.util.Arrays.asList(task, db.config, status, prompt, completion, latency,
        requestId, prompt == null ? "HTTP 503" : null)).update();
  }

  @Test
  void samplesOnePartPerEqualSizeStratum() {
    List<Long> ten = LongStream.range(0, 10).boxed().toList();
    assertThat(CapacityBenchmark.sample(ten, 4)).containsExactly(1L, 3L, 6L, 8L);
    assertThat(CapacityBenchmark.sample(ten, 1)).containsExactly(5L);
    assertThat(CapacityBenchmark.sample(List.of(7L, 8L, 9L), 5)).containsExactly(7L, 8L, 9L);
  }

  @Test
  void runsTheSampleThroughTheQwenStubWithinTheTwoConnectionLimit() throws Exception {
    seedNewestVersion();
    try (QwenStub stub = QwenStub.http(QwenStub.fixture("error-503.response.json"), QwenStub.ok().delayed(100))) {
      QwenService primary = new QwenService(QwenPropertiesTest.bind("base-url=" + stub.url(),
          "allow-plaintext-http=true", "retry-backoff-initial=1ms", "retry-backoff-max=1ms"), "", db.ds, db.txm);
      CapacityBenchmark b = benchmark(primary, Clock.systemUTC());
      assertThat(b.taskType()).isEqualTo("CAPACITY_BENCHMARK");
      Lease lease = claim(b, 3);
      assertThat(lease.fingerprint()).startsWith("capacity-benchmark:3:");
      b.run(lease);

      assertThat(state(lease.taskId())).isEqualTo("SUCCEEDED -");
      BenchmarkReport r = report(lease.taskId());
      assertThat(stub.requests.get()).isEqualTo(4); // three parts, one retried after the 503
      assertThat(stub.maxInFlight.get()).isEqualTo(2);
      assertThat(r.concurrency()).isEqualTo(2);
      assertThat(r.extractorVersion()).isEqualTo("x2");
      assertThat(r.population()).isEqualTo(new Population(1, 4, 3, 0.25));
      assertThat(r.sampledParts()).isEqualTo(3);
      assertThat(r.requests()).isEqualTo(3);
      assertThat(r.failedRequests()).isZero();
      assertThat(r.errors()).isEmpty();
      assertThat(r.attempts()).isEqualTo(4);
      assertThat(r.retries()).isEqualTo(1);
      assertThat(r.promptTokens()).isEqualTo(3 * 61);
      assertThat(r.completionTokens()).isEqualTo(3 * 30);
      assertThat(r.latencyMs().p50()).isGreaterThanOrEqualTo(100);
      assertThat(r.wallMs()).isGreaterThanOrEqualTo(200); // two rounds of two parallel calls
      assertThat(r.projectedBaselineHours()).isPositive();
      verify(engine, times(3)).heartbeat(lease);
    }
  }

  @Test
  void reportsLatencyTokensRetriesAndTheProjection() {
    seedNewestVersion();
    QwenService primary = mock(QwenService.class);
    when(primary.modelConfigId("evidence-1", "finding-1")).thenReturn(db.config);
    when(primary.inputBudgetTokens()).thenReturn(100_000);
    when(primary.concurrency()).thenReturn(1);
    AtomicInteger calls = new AtomicInteger();
    when(primary.chat(anyLong(), eq(db.config), anyList())).thenAnswer(i -> {
      long task = i.getArgument(0);
      int n = calls.incrementAndGet();
      attempt(task, "RETRYABLE_ERROR", 900, null, null, n + "a");
      attempt(task, "SUCCEEDED", 40, 100, 7, n + "a");
      attempt(task, "SUCCEEDED", 10, 50, 3, n + "b");
      return new ChatResult("{\"findings\":[]}", "qwen", 1, 1);
    });
    Clock clock = mock(Clock.class);
    when(clock.instant()).thenReturn(t0, t0.plus(Duration.ofMinutes(90)));
    CapacityBenchmark b = benchmark(primary, clock);
    Lease lease = claim(b, 2);
    b.run(lease);

    BenchmarkReport r = report(lease.taskId());
    assertThat(r).isEqualTo(new BenchmarkReport("x2", db.config, 1, new Population(1, 4, 3, 0.25), 2, 2, 0, Map.of(), 6, 2,
        new Latency(10, 40, 40, 40), 300, 20, 5_400_000, 2.25));
  }

  @Test
  void countsFailedRequestsByKindWithoutLatency() {
    seedNewestVersion();
    QwenService primary = mock(QwenService.class);
    when(primary.modelConfigId("evidence-1", "finding-1")).thenReturn(db.config);
    when(primary.inputBudgetTokens()).thenReturn(100_000);
    when(primary.concurrency()).thenReturn(1);
    QwenException noSlot = mock(QwenException.class);
    when(noSlot.kind()).thenReturn(QwenException.Kind.NO_SLOT);
    when(primary.chat(anyLong(), eq(db.config), anyList())).thenThrow(mock(PrimaryUnavailable.class),
        noSlot);
    Clock clock = mock(Clock.class);
    when(clock.instant()).thenReturn(t0);
    CapacityBenchmark b = benchmark(primary, clock);
    Lease lease = claim(b, 2);
    b.run(lease);

    BenchmarkReport r = report(lease.taskId());
    assertThat(r.requests()).isEqualTo(2);
    assertThat(r.failedRequests()).isEqualTo(2);
    assertThat(r.errors()).isEqualTo(Map.of("BREAKER_OPEN", 1, "NO_SLOT", 1));
    assertThat(r.latencyMs()).isNull();
    assertThat(r.attempts()).isZero();
    assertThat(r.projectedBaselineHours()).isZero();
    assertThat(CapacityBenchmark.JSON.writeValueAsString(r)).contains("\"errors\":{\"BREAKER_OPEN\":1,\"NO_SLOT\":1}");
  }

  @Test
  void anUnexpectedErrorFailsTheRunInsteadOfReportingIt() {
    QwenService primary = mock(QwenService.class);
    when(primary.inputBudgetTokens()).thenReturn(100_000);
    when(primary.concurrency()).thenReturn(1);
    when(primary.chat(anyLong(), anyLong(), anyList())).thenThrow(new IllegalStateException("db down"));
    CapacityBenchmark b = benchmark(primary, Clock.systemUTC());
    Lease lease = claim(b, 1);
    assertThatThrownBy(() -> b.run(lease)).hasRootCauseMessage("db down");
    assertThat(state(lease.taskId())).isEqualTo("RUNNING -");
  }

  @Test
  void failsWithoutAiEligibleParts() {
    db.jdbc.sql("UPDATE extraction_result SET decision = 'DETERMINISTIC_ONLY', est_prompt_tokens = 0").update();
    CapacityBenchmark b = benchmark(mock(QwenService.class), Clock.systemUTC());
    Lease lease = claim(b, 5);
    b.run(lease);
    assertThat(state(lease.taskId())).isEqualTo("FAILED_TERMINAL no AI_ELIGIBLE extraction parts to benchmark");
  }

  @Test
  void failsWithoutAnyExtraction() {
    db.jdbc.sql("DELETE FROM extraction_result").update();
    CapacityBenchmark b = benchmark(mock(QwenService.class), Clock.systemUTC());
    Lease lease = claim(b, 5);
    b.run(lease);
    assertThat(state(lease.taskId())).startsWith("FAILED_TERMINAL");
  }
}
