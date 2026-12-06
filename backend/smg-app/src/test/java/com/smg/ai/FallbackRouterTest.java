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
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/** AT-07 routing, semantic work waits, PR-F020 re-queue on recovery. */
class FallbackRouterTest {
  static final List<Message> SEMANTIC = List.of(new Message("user", "Rate Kafka skill"));
  static final String CHECKPOINT = "{\"cursor\":42}";

  final AiDb db = new AiDb();
  final TestClock clock = new TestClock();
  final TaskEngine engine = EngineFixture.engine(db.ds, Clock.systemUTC());
  final JdbcClient jdbc = JdbcClient.create(db.ds);
  QwenStub primaryStub;
  QwenStub fallbackStub;
  QwenService primary;
  FallbackService fallback;
  FallbackRouter router;
  long primaryCfg;
  long fallbackCfg;

  @AfterEach
  void close() {
    primaryStub.close();
    fallbackStub.close();
    db.close();
  }

  void setup(QwenStub p, QwenStub f, List<String> primaryOpts, String... fallbackOpts) {
    primaryStub = p;
    fallbackStub = f;
    List<String> o = new java.util.ArrayList<>(List.of("base-url=" + p.url(), "allow-plaintext-http=true",
        "slot-wait=0s"));
    o.addAll(primaryOpts);
    primary = new QwenService(QwenPropertiesTest.bind(o.toArray(String[]::new)), "", db.ds, db.tx, clock, d -> { },
        () -> 0.5);
    FallbackProperties fp = props(f.url(), fallbackOpts);
    fallback = new FallbackService(fp, "", jdbc, Clock.systemUTC(), new FallbackQualifications(jdbc),
        new FallbackRecheck(jdbc));
    router = new FallbackRouter(primary, fallback, engine, new FallbackRecheck(jdbc), fp, Clock.systemUTC());
    primaryCfg = primary.modelConfigId("p", "s");
    fallbackCfg = fallback.modelConfigId("p", "s");
  }

  void qualify() {
    jdbc.sql("INSERT INTO fallback_qualification (model_identifier, sample_size, agreement, qualified_by) "
        + "VALUES ('tiny-cpu-model', 20, 0.95, 'admin')").update();
  }

  int n;

  Lease lease() {
    engine.create("task-" + n++, "EXTRACT", 0, Set.of());
    return engine.claimNext("w", Duration.ofMinutes(1)).orElseThrow();
  }

  String state(long id) {
    return jdbc.sql("SELECT state FROM analysis_task WHERE id = ?").param(id).query(String.class).single();
  }

  Optional<String> column(long id, String col) {
    return jdbc.sql("SELECT " + col + " FROM analysis_task WHERE id = ?").param(id).query(String.class).optional();
  }

  List<String> modes(long task) {
    return jdbc.sql("SELECT attempt_mode FROM task_attempt WHERE task_id = ? ORDER BY id").param(task)
        .query(String.class).list();
  }

  @Test
  void healthyPrimaryHandlesTriageAndFallbackIsUntouched() throws Exception {
    setup(QwenStub.http(verdict("ANALYSE_WITH_PRIMARY")), QwenStub.http(verdict("SKIP")), List.of());
    Lease l = lease();
    assertThat(router.triage(l, primaryCfg, fallbackCfg, "item"))
        .contains(new TriageResult(TriageVerdict.ANALYSE_WITH_PRIMARY, Source.PRIMARY));
    assertThat(fallbackStub.requests).hasValue(0);
    assertThat(modes(l.taskId())).containsExactly("PRIMARY");
  }

  @Test
  void exhaustedRetriesRouteTriageToTheFallback() throws Exception {
    setup(QwenStub.http(body(503, "{}")), QwenStub.http(verdict("LOW_VALUE")),
        List.of("retry-max-attempts=2", "breaker-failure-threshold=99"));
    Lease l = lease();
    assertThat(router.triage(l, primaryCfg, fallbackCfg, "item"))
        .contains(new TriageResult(TriageVerdict.LOW_VALUE, Source.FALLBACK));
    assertThat(primaryStub.requests).hasValue(2);
    assertThat(modes(l.taskId())).containsExactly("PRIMARY", "PRIMARY", "FALLBACK");
    assertThat(jdbc.sql("SELECT COUNT(*) FROM fallback_recheck").query(Integer.class).single()).isEqualTo(1);
  }

  @Test
  void openBreakerRoutesTriageToTheFallbackWithoutCallingThePrimary() throws Exception {
    setup(QwenStub.http(body(503, "{}")), QwenStub.http(verdict("ANALYSE_WITH_PRIMARY")),
        List.of("retry-max-attempts=1", "breaker-failure-threshold=1"));
    assertThat(router.triage(lease(), primaryCfg, fallbackCfg, "item")).isPresent();
    assertThat(primary.available()).isFalse();
    assertThat(router.triage(lease(), primaryCfg, fallbackCfg, "item"))
        .contains(new TriageResult(TriageVerdict.ANALYSE_WITH_PRIMARY, Source.FALLBACK));
    assertThat(primaryStub.requests).hasValue(1);
    assertThat(fallbackStub.requests).hasValue(2);
  }

  @Test
  void aRejectedPrimaryCountsAsAnOutageSoTriageFallsBackAndSemanticWorkWaits() throws Exception {
    setup(QwenStub.http(body(400, "{}")), QwenStub.http(verdict("SKIP")), List.of());
    Lease l = lease();
    assertThat(router.triage(l, primaryCfg, fallbackCfg, "item")).hasValueSatisfying(
        r -> assertThat(r.source()).isEqualTo(Source.FALLBACK));
    assertThat(router.semantic(l, primaryCfg, fallbackCfg, SEMANTIC, CHECKPOINT)).isEmpty();
    assertThat(state(l.taskId())).isEqualTo("RETRY_WAIT");
    assertThat(column(l.taskId(), "deferred_reason").orElseThrow()).startsWith("PRIMARY_BAD_RESPONSE REJECTED");
  }

  @Test
  void anInvalidPrimaryVerdictDefersWhenTheFallbackFailsToo() throws Exception {
    setup(QwenStub.http(chat("{\"verdict\":\"???\"}")), QwenStub.http(body(500, "{}")),
        List.of("retry-max-attempts=1"));
    Lease l = lease();
    assertThat(router.triage(l, primaryCfg, fallbackCfg, "item")).isEmpty();
    assertThat(column(l.taskId(), "deferred_reason").orElseThrow())
        .isEqualTo("PRIMARY_BAD_RESPONSE INVALID_RESPONSE; fallback failed: HTTP_RETRYABLE");
  }

  @Test
  void contextLengthTruncationAndInterruptionAreNotWaitedOn() throws Exception {
    setup(QwenStub.http(verdict("SKIP")), QwenStub.http(verdict("SKIP")), List.of());
    for (Kind kind : List.of(Kind.CONTEXT_LENGTH, Kind.TRUNCATED, Kind.INTERRUPTED)) {
      QwenException e = new QwenException(kind, 0);
      assertThatThrownBy(() -> FallbackRouter.waitReason(e)).isSameAs(e);
    }
  }

  @Test
  void triageDefersWhenThePrimaryIsDownAndTheFallbackFailsToo() throws Exception {
    setup(QwenStub.http(body(503, "{}")), QwenStub.http(body(500, "{}")), List.of("retry-max-attempts=1"));
    Lease l = lease();
    assertThat(router.triage(l, primaryCfg, fallbackCfg, "item")).isEmpty();
    assertThat(state(l.taskId())).isEqualTo("RETRY_WAIT");
    assertThat(column(l.taskId(), "deferred_reason").orElseThrow())
        .isEqualTo("PRIMARY_UNAVAILABLE HTTP_RETRYABLE; fallback failed: HTTP_RETRYABLE");
  }

  @Test
  void breakerOpenReasonIsStoredWhenTheFallbackFails() throws Exception {
    setup(QwenStub.http(body(503, "{}")), QwenStub.http(body(500, "{}")),
        List.of("retry-max-attempts=1", "breaker-failure-threshold=1"));
    router.triage(lease(), primaryCfg, fallbackCfg, "item");
    Lease l = lease();
    assertThat(router.triage(l, primaryCfg, fallbackCfg, "item")).isEmpty();
    assertThat(column(l.taskId(), "deferred_reason").orElseThrow()).startsWith("PRIMARY_UNAVAILABLE BREAKER_OPEN");
  }

  @Test
  void semanticWorkWaitsWithAReasonAndACheckpointAndIsNeverScoredUnderTriageOnly() throws Exception {
    setup(QwenStub.http(body(503, "{}")), QwenStub.http(chat("{\"level\":9}")), List.of("retry-max-attempts=1"));
    Lease l = lease();
    assertThat(router.semantic(l, primaryCfg, fallbackCfg, SEMANTIC, CHECKPOINT)).isEmpty();
    assertThat(fallbackStub.requests).hasValue(0);
    assertThat(state(l.taskId())).isEqualTo("RETRY_WAIT");
    assertThat(column(l.taskId(), "deferred_reason").orElseThrow())
        .isEqualTo("PRIMARY_UNAVAILABLE HTTP_RETRYABLE; semantic work needs the primary (fallback authority TRIAGE_ONLY)");
    assertThat(column(l.taskId(), "checkpoint_json")).contains(CHECKPOINT);
    assertThat(column(l.taskId(), "result_json")).isEmpty();
    assertThat(modes(l.taskId())).containsOnly("PRIMARY");
  }

  /** A router whose primary has every slot busy: {@code mock} chat throws NO_SLOT. */
  FallbackRouter busyRouter() {
    QwenService busy = org.mockito.Mockito.mock(QwenService.class);
    org.mockito.Mockito.when(busy.chat(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
        org.mockito.ArgumentMatchers.anyList())).thenThrow(new QwenException(Kind.NO_SLOT, 0));
    org.mockito.Mockito.when(busy.deferFor(Duration.ofMinutes(1), 1)).thenReturn(Duration.ofMinutes(1));
    return new FallbackRouter(busy, fallback, engine, new FallbackRecheck(jdbc), props(fallbackStub.url(),
        "authority=SEMANTIC_QUALIFIED"), Clock.systemUTC());
  }

  @Test
  void slotContentionOnTriageWaitsAndNeverAsksTheFallback() throws Exception {
    qualify();
    setup(QwenStub.http(chat("x")), QwenStub.http(verdict("LOW_VALUE")), List.of(), "authority=SEMANTIC_QUALIFIED");
    Lease l = lease();
    assertThat(busyRouter().triage(l, primaryCfg, fallbackCfg, "item")).isEmpty();
    assertThat(fallbackStub.requests).hasValue(0);
    assertThat(state(l.taskId())).isEqualTo("RETRY_WAIT");
    assertThat(column(l.taskId(), "deferred_reason").orElseThrow()).isEqualTo("PRIMARY_BUSY NO_SLOT");
  }

  @Test
  void slotContentionOnSemanticWorkWaitsEvenForAQualifiedFallback() throws Exception {
    qualify();
    setup(QwenStub.http(chat("x")), QwenStub.http(chat("{\"level\":2}")), List.of(), "authority=SEMANTIC_QUALIFIED");
    Lease l = lease();
    assertThat(busyRouter().semantic(l, primaryCfg, fallbackCfg, SEMANTIC, CHECKPOINT)).isEmpty();
    assertThat(fallbackStub.requests).hasValue(0);
    assertThat(state(l.taskId())).isEqualTo("RETRY_WAIT");
    assertThat(column(l.taskId(), "deferred_reason").orElseThrow()).isEqualTo("PRIMARY_BUSY NO_SLOT");
    assertThat(column(l.taskId(), "checkpoint_json")).contains(CHECKPOINT);
  }

  @Test
  void semanticWorkOnAHealthyPrimaryIsReturned() throws Exception {
    setup(QwenStub.http(chat("{\"level\":3}")), QwenStub.http(chat("fb")), List.of());
    assertThat(router.semantic(lease(), primaryCfg, fallbackCfg, SEMANTIC, CHECKPOINT))
        .hasValueSatisfying(r -> assertThat(r.content()).isEqualTo("{\"level\":3}"));
  }

  @Test
  void qualifiedFallbackMayHandleSemanticWorkDuringAnOutage() throws Exception {
    qualify();
    setup(QwenStub.http(body(503, "{}")), QwenStub.http(chat("{\"level\":2}")), List.of("retry-max-attempts=1"),
        "authority=SEMANTIC_QUALIFIED");
    Lease l = lease();
    assertThat(router.semantic(l, primaryCfg, fallbackCfg, SEMANTIC, CHECKPOINT))
        .hasValueSatisfying(r -> assertThat(r.content()).isEqualTo("{\"level\":2}"));
    assertThat(modes(l.taskId())).containsExactly("PRIMARY", "FALLBACK");
    assertThat(state(l.taskId())).isEqualTo("LEASED");
  }

  @Test
  void qualifiedFallbackFailureStillLeavesTheSemanticWorkWaiting() throws Exception {
    qualify();
    setup(QwenStub.http(body(503, "{}")), QwenStub.http(body(500, "{}")), List.of("retry-max-attempts=1"),
        "authority=SEMANTIC_QUALIFIED");
    Lease l = lease();
    assertThat(router.semantic(l, primaryCfg, fallbackCfg, SEMANTIC, CHECKPOINT)).isEmpty();
    assertThat(state(l.taskId())).isEqualTo("RETRY_WAIT");
    assertThat(column(l.taskId(), "deferred_reason").orElseThrow()).endsWith("fallback failed: HTTP_RETRYABLE");
    assertThat(column(l.taskId(), "checkpoint_json")).contains(CHECKPOINT);
  }

  @Test
  void flaggedVerdictsAreRequeuedToThePrimaryOnlyAfterRecovery() throws Exception {
    setup(QwenStub.http(body(503, "{}")), QwenStub.http(verdict("SKIP"), verdict("ANALYSE_WITH_PRIMARY"),
        verdict("LOW_VALUE")), List.of("retry-max-attempts=1", "breaker-failure-threshold=1"));
    Lease skipped = lease();
    router.triage(skipped, primaryCfg, fallbackCfg, "a");
    router.triage(lease(), primaryCfg, fallbackCfg, "b");
    Lease low = lease();
    router.triage(low, primaryCfg, fallbackCfg, "c");

    assertThat(router.requeueRechecks()).isZero();      // breaker still open
    clock.advance(Duration.ofSeconds(31));              // open period over
    assertThat(router.requeueRechecks()).isEqualTo(2);  // SKIP and LOW_VALUE only
    assertThat(router.requeueRechecks()).isZero();      // nothing pending any more

    List<Long> recheckTasks = jdbc.sql("SELECT recheck_task_id FROM fallback_recheck ORDER BY task_id")
        .query(Long.class).list();
    assertThat(recheckTasks).hasSize(2).doesNotContainNull();
    assertThat(jdbc.sql("SELECT task_type FROM analysis_task WHERE id = ?").param(recheckTasks.get(0))
        .query(String.class).single()).isEqualTo("TRIAGE_RECHECK");
    assertThat(state(recheckTasks.get(0))).isEqualTo("READY");
    // both provenances remain: the FALLBACK attempt on the original task, the re-check is its own task
    assertThat(modes(skipped.taskId())).containsExactly("PRIMARY", "FALLBACK");
    assertThat(jdbc.sql("SELECT COUNT(*) FROM fallback_recheck r JOIN task_attempt a ON a.id = r.fallback_attempt_id "
        + "WHERE a.attempt_mode = 'FALLBACK'").query(Integer.class).single()).isEqualTo(2);
  }

  @Test
  void aRecheckTaskCreatedBeforeACrashIsReusedNotDuplicated() throws Exception {
    setup(QwenStub.http(body(503, "{}")), QwenStub.http(verdict("SKIP")), List.of("retry-max-attempts=1"));
    Lease l = lease();
    router.triage(l, primaryCfg, fallbackCfg, "a");
    long existing = engine.create("fallback-recheck:" + l.taskId(), FallbackRouter.RECHECK_TYPE, 0, Set.of());
    assertThat(router.requeueRechecks()).isEqualTo(1);
    assertThat(jdbc.sql("SELECT recheck_task_id FROM fallback_recheck").query(Long.class).single())
        .isEqualTo(existing);
  }

  String outcome(long flaggedTask) {
    return jdbc.sql("SELECT COALESCE(primary_verdict, '-') || ' ' || (CASE WHEN rechecked_at IS NULL THEN 'unset' "
        + "ELSE 'set' END) FROM fallback_recheck WHERE task_id = ?").param(flaggedTask).query(String.class).single();
  }

  @Test
  void recheckRunsTheTriageOnThePrimaryAndRecordsItsVerdict() throws Exception {
    setup(QwenStub.http(verdict("ANALYSE_WITH_PRIMARY")), QwenStub.http(verdict("SKIP")), List.of());
    Lease flagged = lease();
    fallback.triage(flagged.taskId(), fallbackCfg, "a");
    assertThat(outcome(flagged.taskId())).isEqualTo("- unset");
    Lease re = lease();
    assertThat(router.recheck(re, flagged.taskId(), primaryCfg, "a")).contains(TriageVerdict.ANALYSE_WITH_PRIMARY);
    assertThat(outcome(flagged.taskId())).isEqualTo("ANALYSE_WITH_PRIMARY set");
    assertThat(modes(re.taskId())).containsExactly("PRIMARY");
    assertThat(fallbackStub.requests).hasValue(1); // only the original triage
  }

  @Test
  void recheckWaitsWhileThePrimaryIsDownAndRecordsNothing() throws Exception {
    setup(QwenStub.http(body(503, "{}")), QwenStub.http(verdict("SKIP")), List.of("retry-max-attempts=1"));
    Lease flagged = lease();
    fallback.triage(flagged.taskId(), fallbackCfg, "a");
    Lease re = lease();
    assertThat(router.recheck(re, flagged.taskId(), primaryCfg, "a")).isEmpty();
    assertThat(state(re.taskId())).isEqualTo("RETRY_WAIT");
    assertThat(column(re.taskId(), "deferred_reason").orElseThrow()).startsWith("PRIMARY_UNAVAILABLE");
    assertThat(outcome(flagged.taskId())).isEqualTo("- unset");
  }

  @Test
  void recheckWaitsWhenTheBreakerIsOpen() throws Exception {
    setup(QwenStub.http(body(503, "{}")), QwenStub.http(verdict("SKIP")),
        List.of("retry-max-attempts=1", "breaker-failure-threshold=1"));
    Lease flagged = lease();
    fallback.triage(flagged.taskId(), fallbackCfg, "a");
    router.recheck(lease(), flagged.taskId(), primaryCfg, "a"); // opens the breaker
    Lease re = lease();
    assertThat(router.recheck(re, flagged.taskId(), primaryCfg, "a")).isEmpty();
    assertThat(column(re.taskId(), "deferred_reason")).contains("PRIMARY_UNAVAILABLE BREAKER_OPEN");
  }

  @Test
  void recheckWaitsOnABadResponse() throws Exception {
    setup(QwenStub.http(body(400, "{}")), QwenStub.http(verdict("SKIP")), List.of());
    Lease flagged = lease();
    fallback.triage(flagged.taskId(), fallbackCfg, "a");
    Lease re = lease();
    assertThat(router.recheck(re, flagged.taskId(), primaryCfg, "a")).isEmpty();
    assertThat(column(re.taskId(), "deferred_reason").orElseThrow()).startsWith("PRIMARY_BAD_RESPONSE REJECTED");
    assertThat(outcome(flagged.taskId())).isEqualTo("- unset");
  }
}
