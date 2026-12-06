package com.smg.evidence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.smg.assessment.TestRuns;
import com.smg.ai.FallbackRouter;
import com.smg.ai.FallbackService;
import com.smg.ai.PrimaryUnavailable;
import com.smg.ai.QwenException;
import com.smg.ai.QwenService;
import com.smg.ai.QwenService.ChatResult;
import com.smg.ai.QwenService.Message;
import com.smg.ai.TriageResult;
import com.smg.ai.TriageVerdict;
import com.smg.audit.AuditService;
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

/** ANALYZE: prompt, primary or routed call, validation and one-unit persistence before completion. */
class EvidenceAnalysisTaskTest {
  final EvidenceDb db = new EvidenceDb();

  {
    for (long run : new long[] {7, 8, 9, 10}) {
      TestRuns.create(db.jdbc, run);
    }
  }
  final TaskEngine engine = EngineFixture.engine(db.ds, Clock.systemUTC());
  final JobService jobs = new JobService(db.ds, db.txm, engine, mock(AuditService.class));
  final QwenService primary = mock(QwenService.class);
  final FallbackRouter router = mock(FallbackRouter.class);
  final FallbackService fallback = mock(FallbackService.class);
  final EvidenceAnalysisTask task = new EvidenceAnalysisTask(db.jdbc, engine, jobs, primary, Optional.empty(),
      Optional.empty(), db.evidence);

  EvidenceAnalysisTaskTest() {
    when(primary.modelConfigId("evidence-1", "finding-1")).thenReturn(db.config);
    when(primary.inputBudgetTokens()).thenReturn(235_000 - 2048 - 11_750);
    when(primary.modelConfigId("triage-1", "verdict-1")).thenReturn(55L);
    when(fallback.modelConfigId("triage-1", "verdict-1")).thenReturn(88L);
    when(primary.deferFor(any(), org.mockito.ArgumentMatchers.anyInt())).thenAnswer(i -> i.getArgument(0));
  }

  void triage(Lease lease, TriageVerdict verdict, TriageResult.Source source) {
    when(router.triage(eq(lease), eq(55L), eq(88L), org.mockito.ArgumentMatchers.startsWith("facts {")))
        .thenReturn(Optional.of(new TriageResult(verdict, source)));
  }

  @AfterEach
  void close() {
    db.close();
  }

  /** Qwen replies with {@code content} and records its SUCCEEDED attempt like the real adapter. */
  void reply(String content) {
    when(primary.chat(anyLong(), eq(db.config), anyList())).thenAnswer(i -> {
      db.attempt(i.getArgument(0), db.config);
      return new ChatResult(content, "qwen", 1, 1);
    });
  }

  static String findings(ObjectNode... findings) {
    return "{\"findings\":" + List.of(findings) + "}";
  }

  String result(long taskId) {
    return db.jdbc.sql("SELECT state || ' ' || COALESCE(result_json, '-') FROM analysis_task WHERE id = ?")
        .param(taskId).query(String.class).single();
  }

  Lease claim() {
    return engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
  }

  @Test
  void validatesEveryFindingAndCompletesWithCounts() {
    assertThat(task.taskType()).isEqualTo("ANALYZE");
    reply(findings(db.finding(), db.finding(), db.finding().put("claimType", "MAGIC"), db.finding().put("x", 1)));
    task.submit(7, "x1", db.versions());
    Lease lease = claim();
    assertThat(lease.fingerprint()).isEqualTo("analyze:" + db.result + ":" + db.config + ":1.1.0");
    task.run(lease);
    assertThat(result(lease.taskId())).isEqualTo("SUCCEEDED {\"accepted\":1,\"reused\":1,\"quarantined\":2}");
    assertThat(db.count("technical_observation")).isOne();
    assertThat(db.jdbc.sql("SELECT reason FROM quarantined_finding ORDER BY id").query(String.class).list())
        .containsExactly("CLAIM_TYPE_UNKNOWN", "SCHEMA_INVALID");
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM quarantined_finding q JOIN task_attempt a ON a.id = q.attempt_id "
        + "WHERE a.task_id = ?").param(lease.taskId()).query(Long.class).single()).isEqualTo(2);
    assertThat(db.count("claim_validation")).isEqualTo(3);
  }

  @Test
  void anAnalysedInputIsAttachedAndNeverSentToQwenAgain() {
    reply(findings(db.finding()));
    task.submit(7, "x1", db.versions());
    task.submit(8, "x1", db.versions());
    task.submit(9, "other-extractor", db.versions());
    task.run(claim());
    task.submit(10, "x1", db.versions());
    assertThat(engine.claimNext("w", Duration.ofMinutes(5))).isEmpty();
    verify(primary, times(1)).chat(anyLong(), anyLong(), anyList());
    assertThat(db.count("analysis_task")).isEqualTo(2); // the seed task and one ANALYZE
    assertThat(db.count("task_subscriber")).isEqualTo(3);
  }

  @Test
  void aRunSubscribesOnlyToTheVersionsItsExtractionHandled() {
    task.submit(7, "x1", List.of());
    task.submit(8, "x1", List.of(db.version + 1000));
    assertThat(engine.claimNext("w", Duration.ofMinutes(5))).isEmpty();
    task.submit(9, "x1", db.versions());
    assertThat(claim().fingerprint()).startsWith("analyze:" + db.result + ":");
  }

  @Test
  void aReplyThatIsNotTheEnvelopeIsQuarantined() {
    reply("Sure! Here is my analysis.");
    task.submit(7, "x1", db.versions());
    Lease lease = claim();
    task.run(lease);
    assertThat(result(lease.taskId())).isEqualTo("SUCCEEDED {\"accepted\":0,\"reused\":0,\"quarantined\":1}");
    assertThat(db.jdbc.sql("SELECT reason || ' ' || finding_json FROM quarantined_finding").query(String.class)
        .single()).isEqualTo("SCHEMA_INVALID {}");
  }

  @Test
  void aDeferredRouteWritesNothingAndLeavesTheTaskUnfinished() {
    EvidenceAnalysisTask routed = new EvidenceAnalysisTask(db.jdbc, engine, jobs, primary, Optional.of(router),
        Optional.of(fallback), db.evidence);
    when(fallback.modelConfigId("evidence-1", "finding-1")).thenReturn(77L);
    routed.submit(7, "x1", db.versions());
    Lease lease = claim();
    triage(lease, TriageVerdict.ANALYSE_WITH_PRIMARY, TriageResult.Source.PRIMARY);
    when(router.semantic(eq(lease), eq(db.config), eq(77L), anyList(), eq("{\"extractionResult\":" + db.result + "}")))
        .thenReturn(Optional.empty());
    routed.run(lease);
    assertThat(result(lease.taskId())).isEqualTo("RUNNING -");
    assertThat(db.count("technical_observation") + db.count("quarantined_finding")).isZero();
    verify(primary, never()).chat(anyLong(), anyLong(), anyList());
  }

  RuntimeException qwen(QwenException.Kind kind) {
    QwenException e = mock(QwenException.class);
    when(e.kind()).thenReturn(kind);
    return e;
  }

  /** Runs the task with a primary that throws {@code down}; asserts it waits without spending the retry budget. */
  String deferred(RuntimeException down) {
    when(primary.chat(anyLong(), anyLong(), anyList())).thenThrow(down);
    task.submit(7, "x1", db.versions());
    Lease lease = claim();
    String budget = "SELECT max_attempts - attempt_count FROM analysis_task WHERE id = ?";
    long before = db.jdbc.sql(budget).param(lease.taskId()).query(Long.class).single();
    task.run(lease);
    verify(primary).deferFor(EvidenceAnalysisTask.DEFER_FOR, lease.attempt()); // backoff grows per deferral
    assertThat(db.jdbc.sql(budget).param(lease.taskId()).query(Long.class).single()).as("budget kept")
        .isEqualTo(before + 1);
    assertThat(db.count("technical_observation") + db.count("quarantined_finding")).isZero();
    assertThat(db.jdbc.sql("SELECT checkpoint_json FROM analysis_task WHERE id = ?").param(lease.taskId())
        .query(String.class).single()).isEqualTo("{\"extractionResult\":" + db.result + "}");
    return db.jdbc.sql("SELECT state || ' ' || deferred_reason FROM analysis_task WHERE id = ?")
        .param(lease.taskId()).query(String.class).single();
  }

  @Test
  void withoutAFallbackAnOpenBreakerDefersTheTask() {
    assertThat(deferred(mock(PrimaryUnavailable.class))).isEqualTo("RETRY_WAIT PRIMARY_UNAVAILABLE BREAKER_OPEN");
  }

  @Test
  void withoutAFallbackExhaustedRetriesDeferTheTask() {
    assertThat(deferred(qwen(QwenException.Kind.HTTP_RETRYABLE)))
        .isEqualTo("RETRY_WAIT PRIMARY_UNAVAILABLE HTTP_RETRYABLE");
  }

  @Test
  void withoutAFallbackSlotContentionDefersTheTask() {
    assertThat(deferred(qwen(QwenException.Kind.NO_SLOT))).isEqualTo("RETRY_WAIT PRIMARY_BUSY NO_SLOT");
  }

  @ParameterizedTest
  @ValueSource(strings = {"REJECTED", "REDIRECT", "TLS", "INVALID_RESPONSE"})
  void aBadResponseDefersTheTaskAndItSucceedsOnceTheCauseIsFixed(String name) {
    QwenException.Kind kind = QwenException.Kind.valueOf(name);
    assertThat(deferred(qwen(kind))).isEqualTo("RETRY_WAIT PRIMARY_BAD_RESPONSE " + kind);
    db.jdbc.sql("UPDATE analysis_task SET lease_until = NULL").update(); // the backoff has passed
    org.mockito.Mockito.doAnswer(i -> { // the earlier stub throws, so it cannot be re-stubbed with when()
      db.attempt(i.getArgument(0), db.config);
      return new ChatResult(findings(db.finding()), "qwen", 1, 1);
    }).when(primary).chat(anyLong(), eq(db.config), anyList());
    Lease lease = claim();
    task.run(lease);
    assertThat(result(lease.taskId())).isEqualTo("SUCCEEDED {\"accepted\":1,\"reused\":0,\"quarantined\":0}");
  }

  @ParameterizedTest
  @ValueSource(strings = {"TRUNCATED", "INTERRUPTED"})
  void aTruncatedOrInterruptedCallStillPropagates(String name) {
    RuntimeException failure = qwen(QwenException.Kind.valueOf(name));
    when(primary.chat(anyLong(), anyLong(), anyList())).thenThrow(failure);
    task.submit(7, "x1", db.versions());
    Lease lease = claim();
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> task.run(lease)).isSameAs(failure);
  }

  @Test
  void aRoutedReplyIsRecordedUnderTheModelThatAnswered() {
    EvidenceAnalysisTask routed = new EvidenceAnalysisTask(db.jdbc, engine, jobs, primary, Optional.of(router),
        Optional.of(fallback), db.evidence);
    long fallbackConfig = db.insert("INSERT INTO model_config_version (model_identifier, endpoint_ref, prompt_version, "
        + "schema_version, transport) VALUES ('cpu', 'https://f', 'evidence-1', 'finding-1', 'HTTPS')");
    when(fallback.modelConfigId("evidence-1", "finding-1")).thenReturn(fallbackConfig);
    routed.submit(7, "x1", db.versions());
    Lease lease = claim();
    triage(lease, TriageVerdict.ANALYSE_WITH_PRIMARY, TriageResult.Source.FALLBACK);
    when(router.semantic(eq(lease), eq(db.config), eq(fallbackConfig), anyList(), anyStringJson())).thenAnswer(i -> {
      db.attempt(lease.taskId(), fallbackConfig, "FALLBACK");
      return Optional.of(new ChatResult(findings(db.finding()), "cpu", null, null));
    });
    routed.run(lease);
    assertThat(result(lease.taskId())).startsWith("SUCCEEDED {\"accepted\":1");
    assertThat(db.jdbc.sql("SELECT model_config_id FROM technical_observation").query(Long.class).single())
        .isEqualTo(fallbackConfig);
  }

  EvidenceAnalysisTask routed() {
    return new EvidenceAnalysisTask(db.jdbc, engine, jobs, primary, Optional.of(router), Optional.of(fallback),
        db.evidence);
  }

  @Test
  void aTriagedAwayPartEndsWithoutAnyClaimAndNeverReachesSemanticWork() {
    EvidenceAnalysisTask routed = routed();
    routed.submit(7, "x1", db.versions());
    Lease lease = claim();
    triage(lease, TriageVerdict.LOW_VALUE, TriageResult.Source.FALLBACK);
    routed.run(lease);
    assertThat(result(lease.taskId())).isEqualTo("SUCCEEDED {\"triage\":\"LOW_VALUE\",\"source\":\"FALLBACK\"}");
    verify(router, never()).semantic(any(), anyLong(), anyLong(), anyList(), any());
    assertThat(db.count("technical_observation") + db.count("quarantined_finding")).isZero();
  }

  @Test
  void aHealthyPrimaryIsNotTriagedSoEachPartCostsOneQwenCall() {
    when(primary.available()).thenReturn(true);
    EvidenceAnalysisTask routed = routed();
    routed.submit(7, "x1", db.versions());
    Lease lease = claim();
    when(router.semantic(eq(lease), eq(db.config), eq(77L), anyList(), anyStringJson())).thenAnswer(i -> {
      db.attempt(lease.taskId(), db.config);
      return Optional.of(new ChatResult(findings(db.finding()), "qwen", 1, 1));
    });
    when(fallback.modelConfigId("evidence-1", "finding-1")).thenReturn(77L);
    routed.run(lease);
    assertThat(result(lease.taskId())).startsWith("SUCCEEDED {\"accepted\":1");
    verify(router, never()).triage(any(), anyLong(), anyLong(), anyString());
    verify(router, times(1)).semantic(any(), anyLong(), anyLong(), anyList(), any());
    verify(primary, never()).chat(anyLong(), anyLong(), anyList());
  }

  @Test
  void aDeferredTriageStopsTheTask() {
    EvidenceAnalysisTask routed = routed();
    routed.submit(7, "x1", db.versions());
    Lease lease = claim();
    when(router.triage(eq(lease), eq(55L), eq(88L), anyString())).thenReturn(Optional.empty());
    routed.run(lease);
    assertThat(result(lease.taskId())).isEqualTo("RUNNING -");
    verify(router, never()).semantic(any(), anyLong(), anyLong(), anyList(), any());
  }

  @Test
  void aReanalysisUsesThePrimaryOnlyWithoutTriage() {
    EvidenceAnalysisTask routed = routed();
    assertThat(routed.reanalyse(db.result)).isTrue();
    assertThat(routed.reanalyse(db.result)).as("queued once").isFalse();
    Lease lease = claim();
    assertThat(lease.fingerprint()).isEqualTo("reassess:" + db.result + ":" + db.config + ":1.1.0");
    reply(findings(db.finding()));
    routed.run(lease);
    assertThat(result(lease.taskId())).startsWith("SUCCEEDED {\"accepted\":1");
    verify(router, never()).triage(any(), anyLong(), anyLong(), anyString());
    verify(router, never()).semantic(any(), anyLong(), anyLong(), anyList(), any());
  }

  @Test
  void aReanalysisWaitsForAnUnavailablePrimaryEvenWithAFallback() {
    EvidenceAnalysisTask routed = routed();
    routed.reanalyse(db.result);
    Lease lease = claim();
    when(primary.chat(anyLong(), anyLong(), anyList())).thenThrow(mock(PrimaryUnavailable.class));
    routed.run(lease);
    assertThat(db.jdbc.sql("SELECT state || ' ' || deferred_reason FROM analysis_task WHERE id = ?")
        .param(lease.taskId()).query(String.class).single()).isEqualTo("RETRY_WAIT PRIMARY_UNAVAILABLE BREAKER_OPEN");
    verify(router, never()).semantic(any(), anyLong(), anyLong(), anyList(), any());
  }

  @Test
  void triageSeesTheFactsAndNumberedLinesAndIsBounded() {
    String item = EvidenceAnalysisTask.triageItem(db.part());
    assertThat(item).startsWith("facts {\"files\"").contains("\nfile " + EvidenceDb.SOURCE + "\n class Repo {\n+  String q")
        .hasSizeLessThan(EvidenceAnalysisTask.TRIAGE_ITEM_CHARS);
    Part p = db.part();
    Part big = new Part(p.resultId(), p.versionId(), p.extractorVersion(), p.inputFingerprint(), p.factsJson(),
        java.util.Map.of("a", new Part.FileFacts(java.util.Set.of(), java.util.Map.of(1, "x".repeat(9000)))),
        p.projectRef(), p.externalId(), p.revision());
    assertThat(EvidenceAnalysisTask.triageItem(big)).hasSize(EvidenceAnalysisTask.TRIAGE_ITEM_CHARS);
  }

  static String anyStringJson() {
    return org.mockito.ArgumentMatchers.startsWith("{\"extractionResult\":");
  }

  @Test
  void promptCarriesContractFactsCompetenciesAndNumberedLines() {
    Part part = db.part();
    List<Message> prompt = EvidenceAnalysisTask.prompt(task.header(part), Budget.units(part));
    assertThat(prompt).extracting(Message::role).containsExactly("system", "user");
    assertThat(prompt.get(0).content()).isEqualTo(EvidenceAnalysisTask.SYSTEM)
        .contains("KAFKA_MANUAL_COMMIT, PARAMETERIZED_SQL, SQL_STRING_CONCATENATION, UNIT_TEST_ADDED");
    assertThat(prompt.get(1).content()).startsWith("objectVersionId " + db.version + "\nfacts {\"files\"")
        .contains("\ncompetencies\ntaxonomyVersionId " + db.taxonomy + " competencyId " + db.competency
            + " JAVA_DATA Java data access\nfile ")
        .contains("file " + EvidenceDb.SOURCE + "\n1  class Repo {\n2 +  String q")
        .endsWith("file " + EvidenceDb.TEST + "\n1 +@Test\n2 +void works() {}\n3 +}\n");
  }
}
