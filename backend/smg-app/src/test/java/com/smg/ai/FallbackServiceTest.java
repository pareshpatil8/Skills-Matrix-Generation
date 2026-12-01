package com.smg.ai;

import static com.smg.ai.FallbackFixtures.chat;
import static com.smg.ai.FallbackFixtures.props;
import static com.smg.ai.FallbackFixtures.verdict;
import static com.smg.ai.QwenStub.body;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.ai.QwenException.Kind;
import com.smg.ai.QwenService.Message;
import com.smg.ai.TriageResult.Source;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/** CR-02 authority, FALLBACK attempts, own concurrency limit (PR-F019). */
class FallbackServiceTest {
  static final String ITEM = "Updates package-lock.json";

  final AiDb db = new AiDb();
  QwenStub stub;

  @AfterEach
  void close() {
    if (stub != null) {
      stub.close();
    }
    db.close();
  }

  FallbackService service(String... overrides) {
    JdbcClient jdbc = JdbcClient.create(db.ds);
    return new FallbackService(props(stub.url(), overrides), "", jdbc, Clock.systemUTC(),
        new FallbackQualifications(jdbc), new FallbackRecheck(jdbc));
  }

  List<Map<String, Object>> attempts() {
    return db.jdbc.sql("SELECT attempt_mode, status, failure_reason, prompt_tokens, completion_tokens "
        + "FROM task_attempt ORDER BY id").query().listOfRows();
  }

  int rechecks() {
    return db.jdbc.sql("SELECT COUNT(*) FROM fallback_recheck").query(Integer.class).single();
  }

  void qualify() {
    db.jdbc.sql("INSERT INTO fallback_qualification (model_identifier, sample_size, agreement, qualified_by) "
        + "VALUES ('tiny-cpu-model', 20, 0.95, 'admin')").update();
  }

  @Test
  void triageRecordsAFallbackAttemptAndReturnsOnlyAVerdict() throws Exception {
    stub = QwenStub.http(verdict("ANALYSE_WITH_PRIMARY"));
    FallbackService s = service();
    long task = db.task();
    long cfg = s.modelConfigId("triage-1", "verdict-1");
    assertThat(s.triage(task, cfg, ITEM)).isEqualTo(new TriageResult(TriageVerdict.ANALYSE_WITH_PRIMARY, Source.FALLBACK));
    assertThat(attempts()).hasSize(1);
    assertThat(attempts().get(0)).containsEntry("ATTEMPT_MODE", "FALLBACK").containsEntry("STATUS", "SUCCEEDED");
    assertThat(attempts().get(0).get("PROMPT_TOKENS")).hasToString("5");
    assertThat(attempts().get(0).get("COMPLETION_TOKENS")).hasToString("3");
    assertThat(rechecks()).isZero();
    assertThat(db.jdbc.sql("SELECT transport FROM model_config_version WHERE id = ?").param(cfg).query(String.class)
        .single()).isEqualTo("HTTP");
    assertThat(stub.paths).containsExactly("POST /v1/chat/completions");
  }

  @Test
  void droppedWorkIsFlaggedForRecheckOnceAndAnalyseIsNot() throws Exception {
    stub = QwenStub.http(verdict("SKIP"), verdict("LOW_VALUE"), verdict("SKIP"));
    FallbackService s = service();
    long t1 = db.task();
    long t2 = db.task();
    long cfg = s.modelConfigId("p", "s");
    assertThat(s.triage(t1, cfg, ITEM).verdict()).isEqualTo(TriageVerdict.SKIP);
    assertThat(s.triage(t2, cfg, ITEM).verdict()).isEqualTo(TriageVerdict.LOW_VALUE);
    assertThat(s.triage(t1, cfg, ITEM).verdict()).isEqualTo(TriageVerdict.SKIP);
    assertThat(db.jdbc.sql("SELECT task_id, verdict FROM fallback_recheck ORDER BY task_id").query().listOfRows())
        .extracting(r -> r.get("VERDICT")).containsExactly("SKIP", "LOW_VALUE");
    assertThat(db.jdbc.sql("SELECT fallback_attempt_id FROM fallback_recheck WHERE task_id = ?").param(t1)
        .query(Long.class).single()).isEqualTo(1L);
  }

  @Test
  void invalidAnswerIsRejectedAndRecordedWithoutBodyOrFlag() throws Exception {
    stub = QwenStub.http(chat("{\"verdict\":\"MAYBE\",\"claims\":[\"Kafka L9\"]}"));
    FallbackService s = service();
    long task = db.task();
    long cfg = s.modelConfigId("p", "s");
    assertThatThrownBy(() -> s.triage(task, cfg, ITEM)).isInstanceOfSatisfying(QwenException.class,
        e -> assertThat(e.kind()).isEqualTo(Kind.INVALID_RESPONSE));
    assertThat(attempts().get(0)).containsEntry("STATUS", "REJECTED").containsEntry("FAILURE_REASON",
        "INVALID_RESPONSE 200");
    assertThat(rechecks()).isZero();
  }

  @Test
  void httpFailureIsOneAttemptWithNoRetry() throws Exception {
    stub = QwenStub.http(body(503, "{}"));
    FallbackService s = service();
    long task = db.task();
    long cfg = s.modelConfigId("p", "s");
    assertThatThrownBy(() -> s.triage(task, cfg, ITEM)).isInstanceOfSatisfying(QwenException.class,
        e -> assertThat(e.kind()).isEqualTo(Kind.HTTP_RETRYABLE));
    assertThat(stub.requests).hasValue(1);
    assertThat(attempts().get(0)).containsEntry("STATUS", "RETRYABLE_ERROR").containsEntry("FAILURE_REASON",
        "HTTP_RETRYABLE 503");
  }

  @Test
  void triageOnlyRefusesSemanticCompletions() throws Exception {
    stub = QwenStub.http(chat("anything"));
    FallbackService s = service();
    assertThat(s.authority()).isEqualTo(FallbackProperties.Authority.TRIAGE_ONLY);
    long task = db.task();
    assertThatThrownBy(() -> s.complete(task, 1, List.of(new Message("user", "x"))))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("TRIAGE_ONLY");
    assertThat(stub.requests).hasValue(0);
    assertThat(attempts()).isEmpty();
  }

  @Test
  void semanticQualifiedRefusedAtStartupWithoutAQualificationRecord() throws Exception {
    stub = QwenStub.http(chat("x"));
    assertThatThrownBy(() -> service("authority=SEMANTIC_QUALIFIED")).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("fallback_qualification").hasMessageContaining("tiny-cpu-model");
    // a record for another model does not help
    db.jdbc.sql("INSERT INTO fallback_qualification (model_identifier, sample_size, agreement, qualified_by) "
        + "VALUES ('other-model', 20, 0.95, 'admin')").update();
    assertThatThrownBy(() -> service("authority=SEMANTIC_QUALIFIED")).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void semanticQualifiedWithARecordAllowsCompletionsAsFallbackAttempts() throws Exception {
    stub = QwenStub.http(chat("{\"level\":3}"));
    qualify();
    FallbackService s = service("authority=SEMANTIC_QUALIFIED");
    long task = db.task();
    long cfg = s.modelConfigId("p", "s");
    assertThat(s.complete(task, cfg, List.of(new Message("user", "x"))).content()).isEqualTo("{\"level\":3}");
    assertThat(attempts().get(0)).containsEntry("ATTEMPT_MODE", "FALLBACK");
  }

  @Test
  void ownConcurrencyLimitOfOneRejectsAParallelCallWithoutAnAttempt() throws Exception {
    stub = QwenStub.http(verdict("SKIP").delayed(400));
    FallbackService s = service();
    long t1 = db.task();
    long t2 = db.task();
    long cfg = s.modelConfigId("p", "s");
    CompletableFuture<TriageResult> first = CompletableFuture.supplyAsync(() -> s.triage(t1, cfg, ITEM));
    while (stub.inFlight.get() == 0) {
      Thread.sleep(5);
    }
    assertThatThrownBy(() -> s.triage(t2, cfg, ITEM)).isInstanceOfSatisfying(QwenException.class,
        e -> assertThat(e.kind()).isEqualTo(Kind.NO_SLOT));
    assertThat(first.get().verdict()).isEqualTo(TriageVerdict.SKIP);
    assertThat(stub.maxInFlight).hasValue(1);
    assertThat(attempts()).hasSize(1);
    // the permit is back
    assertThat(s.triage(t2, cfg, ITEM).verdict()).isEqualTo(TriageVerdict.SKIP);
  }

  @Test
  void higherLimitAllowsParallelCallsAndWaitingCallerGetsAPermit() throws Exception {
    stub = QwenStub.http(verdict("ANALYSE_WITH_PRIMARY").delayed(200));
    FallbackService s = service("max-concurrency=2", "concurrency-wait=5s");
    long cfg = s.modelConfigId("p", "s");
    List<Long> tasks = List.of(db.task(), db.task(), db.task());
    List<CompletableFuture<TriageResult>> all = tasks.stream()
        .map(t -> CompletableFuture.supplyAsync(() -> s.triage(t, cfg, ITEM))).toList();
    for (CompletableFuture<TriageResult> f : all) {
      assertThat(f.get().source()).isEqualTo(Source.FALLBACK);
    }
    assertThat(stub.maxInFlight.get()).isEqualTo(2);
    assertThat(attempts()).hasSize(3);
  }

  @Test
  void interruptedWhileWaitingForAPermit() throws Exception {
    stub = QwenStub.http(verdict("SKIP"));
    FallbackService s = service("concurrency-wait=5s");
    long task = db.task();
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> s.triage(task, 1, ITEM)).isInstanceOfSatisfying(QwenException.class,
          e -> assertThat(e.kind()).isEqualTo(Kind.INTERRUPTED));
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void bearerKeyIsSentWhenConfigured() throws Exception {
    stub = QwenStub.http(verdict("SKIP"));
    JdbcClient jdbc = JdbcClient.create(db.ds);
    FallbackService s = new FallbackService(props(stub.url()), "k-1", jdbc, Clock.systemUTC(),
        new FallbackQualifications(jdbc), new FallbackRecheck(jdbc));
    long task = db.task();
    s.triage(task, s.modelConfigId("p", "s"), ITEM);
    assertThat(stub.headers.get(0).getFirst("Authorization")).isEqualTo("Bearer k-1");
  }
}
