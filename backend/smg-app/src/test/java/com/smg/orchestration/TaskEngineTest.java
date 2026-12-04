package com.smg.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;

class TaskEngineTest {
  static final Duration LEASE = Duration.ofMinutes(1);
  static final Duration MICRO = Duration.ofNanos(1_000);

  final TestDb db = new TestDb();
  final TaskEngine engine = db.engine();

  @AfterEach
  void close() {
    db.close();
  }

  long task(String fp, int priority, Long... deps) {
    return engine.create(fp, "EXTRACT", priority, Set.of(deps));
  }

  Lease claim(String worker) {
    return engine.claimNext(worker, LEASE).orElseThrow();
  }

  Lease toValidating(Lease lease) {
    engine.start(lease);
    engine.beginValidation(lease);
    return lease;
  }

  void succeed(Lease lease) {
    engine.complete(toValidating(lease), "{\"ok\":true}");
  }

  OffsetDateTime leaseUntil(long id) {
    return db.jdbc.sql("SELECT lease_until FROM analysis_task WHERE id = ?").param(id)
        .query((rs, n) -> rs.getObject(1, OffsetDateTime.class)).list().get(0);
  }

  OffsetDateTime now() {
    return db.clock.instant().atOffset(ZoneOffset.UTC);
  }

  @Test
  void claimReturnsLeaseWithTaskIdentity() {
    long id = engine.create("fp-1", "EXTRACT", 0, Set.of());
    Lease lease = engine.claimNext("w1", LEASE).orElseThrow();
    assertThat(lease).isEqualTo(new Lease(id, "w1", 1, LEASE, "fp-1", "EXTRACT", null));
    assertThat(db.state(id)).isEqualTo("LEASED");
    assertThat(leaseUntil(id)).isEqualTo(now().plus(LEASE));
    assertThat(engine.claimNext("w2", LEASE)).isEmpty();
  }

  @Test
  void claimsByPriorityThenAge() {
    long low = task("low", 1);
    long high1 = task("high1", 5);
    long high2 = task("high2", 5);
    assertThat(claim("w").taskId()).isEqualTo(high1);
    assertThat(claim("w").taskId()).isEqualTo(high2);
    assertThat(claim("w").taskId()).isEqualTo(low);
  }

  @Test
  void dependentRunsOnlyAfterAllDependenciesSucceed() {
    long a = task("a", 0);
    long b = task("b", 0);
    long c = task("c", 9, a, b);
    long d = task("d", 9, c);
    assertThat(db.state(c)).isEqualTo("PENDING");
    Lease la = claim("w");
    Lease lb = claim("w");
    assertThat(Set.of(la.taskId(), lb.taskId())).isEqualTo(Set.of(a, b));
    assertThat(engine.claimNext("w", LEASE)).isEmpty();

    succeed(la);
    assertThat(db.state(c)).isEqualTo("PENDING");
    assertThat(engine.claimNext("w", LEASE)).isEmpty();
    succeed(lb);
    assertThat(db.state(c)).isEqualTo("READY");
    assertThat(db.state(d)).isEqualTo("PENDING");
    Lease lc = claim("w");
    assertThat(lc.taskId()).isEqualTo(c);
    succeed(lc);
    assertThat(claim("w").taskId()).isEqualTo(d);
  }

  @Test
  void dependencyAlreadySucceededDoesNotBlock() {
    long a = task("a", 0);
    succeed(claim("w"));
    long pendingDep = task("p", 0);
    long b = task("b", 0, a, pendingDep);
    assertThat(db.jdbc.sql("SELECT pending_deps FROM analysis_task WHERE id = ?").param(b).query(Integer.class).single())
        .isEqualTo(1);
    long c = task("c", 0, a);
    assertThat(db.state(c)).isEqualTo("READY");
  }

  /** Edges may only point at existing tasks, so a cycle (or a forward reference) cannot be created. */
  @Test
  void unknownDependencyRejectedAndNothingWritten() {
    long a = task("a", 0);
    assertThatThrownBy(() -> task("b", 0, a, a + 1000)).isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("unknown dependency");
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM analysis_task").query(Integer.class).single()).isEqualTo(1);
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM task_dependency").query(Integer.class).single()).isZero();
  }

  @Test
  void duplicateFingerprintRejected() {
    task("same", 0);
    assertThatThrownBy(() -> task("same", 0)).isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void claimValidatesArguments() {
    assertThatThrownBy(() -> engine.claimNext(" ", LEASE)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> engine.claimNext("w", Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> engine.claimNext("w", Duration.ofSeconds(-1))).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void skipsTaskLockedByAnotherTransaction() throws Exception {
    long locked = task("locked", 9);
    long free = task("free", 0);
    try (Connection other = db.ds.getConnection(); Statement s = other.createStatement()) {
      other.setAutoCommit(false);
      try (ResultSet rs = s.executeQuery("SELECT id FROM analysis_task WHERE id = " + locked + " FOR UPDATE")) {
        assertThat(rs.next()).isTrue();
      }
      assertThat(claim("w").taskId()).isEqualTo(free);
      other.rollback();
    }
    assertThat(claim("w").taskId()).isEqualTo(locked);
  }

  @Test
  void lifecycleStoresResultAndClearsLease() {
    long id = task("t", 0);
    Lease lease = claim("w");
    engine.start(lease);
    assertThat(db.state(id)).isEqualTo("RUNNING");
    engine.beginValidation(lease);
    assertThat(db.state(id)).isEqualTo("VALIDATING");
    engine.complete(lease, "{\"observations\":2}");
    assertThat(db.jdbc.sql("SELECT state, lease_owner, lease_until, result_json FROM analysis_task WHERE id = ?")
        .param(id).query((rs, n) -> rs.getString(1) + rs.getString(2) + rs.getObject(3) + rs.getString(4)).single())
        .isEqualTo("SUCCEEDEDnullnull{\"observations\":2}");
  }

  @Test
  void invalidTransitionsRejectedWithoutChange() {
    long id = task("t", 0);
    Lease lease = claim("w");
    assertThatThrownBy(() -> engine.complete(lease, "{}")).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("LEASED -> SUCCEEDED");
    assertThatThrownBy(() -> engine.beginValidation(lease)).isInstanceOf(IllegalStateException.class);
    assertThat(db.state(id)).isEqualTo("LEASED");
    engine.start(lease);
    assertThatThrownBy(() -> engine.start(lease)).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("RUNNING -> RUNNING");
    assertThatThrownBy(() -> engine.complete(lease, "{}")).isInstanceOf(IllegalStateException.class);
    assertThat(db.state(id)).isEqualTo("RUNNING");
  }

  @Test
  void succeededTaskIsNeverClaimedOrTouchedAgain() {
    long id = task("t", 0);
    Lease lease = claim("w");
    succeed(lease);
    db.clock.advance(Duration.ofHours(1));
    assertThat(engine.recoverExpiredLeases()).isZero();
    assertThat(engine.claimNext("w", LEASE)).isEmpty();
    assertThatThrownBy(() -> engine.fail(lease, "late", true)).isInstanceOf(LeaseLostException.class);
    assertThat(db.state(id)).isEqualTo("SUCCEEDED");
  }

  @Test
  void heartbeatExtendsLeaseForHolder() {
    long id = task("t", 0);
    Lease lease = claim("w");
    db.clock.advance(Duration.ofSeconds(50));
    engine.heartbeat(lease);
    assertThat(leaseUntil(id)).isEqualTo(now().plus(LEASE));
    db.clock.advance(Duration.ofSeconds(50));
    assertThat(engine.recoverExpiredLeases()).isZero();
    succeed(lease);
  }

  @Test
  void heartbeatByNonHolderRejected() {
    long id = task("t", 0);
    Lease lease = claim("w");
    Lease other = new Lease(id, "intruder", 1, LEASE, "t", "EXTRACT", null);
    OffsetDateTime until = leaseUntil(id);
    assertThatThrownBy(() -> engine.heartbeat(other)).isInstanceOf(LeaseLostException.class)
        .hasMessage("worker intruder no longer holds task " + id + " attempt 1");
    assertThat(leaseUntil(id)).isEqualTo(until);
    engine.heartbeat(lease);
  }

  @Test
  void leaseIsLostExactlyAtExpiry() {
    task("t", 0);
    Lease lease = claim("w");
    db.clock.advance(LEASE.minus(MICRO));
    engine.heartbeat(lease);
    db.clock.advance(LEASE);
    assertThatThrownBy(() -> engine.heartbeat(lease)).isInstanceOf(LeaseLostException.class);
    assertThatThrownBy(() -> engine.start(lease)).isInstanceOf(LeaseLostException.class);
  }

  @Test
  void expiredLeaseRecoveredOnceAndStaleHolderFenced() {
    long id = task("t", 0);
    Lease first = claim("w");
    db.clock.advance(LEASE.minus(MICRO));
    assertThat(engine.recoverExpiredLeases()).isZero();
    db.clock.advance(MICRO);
    assertThat(engine.recoverExpiredLeases()).isEqualTo(1);
    assertThat(engine.recoverExpiredLeases()).isZero();
    assertThat(db.state(id)).isEqualTo("READY");
    assertThat(leaseUntil(id)).isNull();

    Lease second = claim("w");
    assertThat(second.attempt()).isEqualTo(2);
    assertThatThrownBy(() -> engine.start(first)).isInstanceOf(LeaseLostException.class);
    succeed(second);
  }

  @Test
  void recoveryWithoutBudgetFailsTerminally() {
    long id = task("t", 0);
    for (int i = 0; i < TestDb.PROPS.maxAttempts(); i++) {
      claim("w");
      db.clock.advance(LEASE);
      assertThat(engine.recoverExpiredLeases()).isEqualTo(1);
    }
    assertThat(db.state(id)).isEqualTo("FAILED_TERMINAL");
    assertThat(db.jdbc.sql("SELECT last_error FROM analysis_task WHERE id = ?").param(id).query(String.class).single())
        .contains("retry budget exhausted");
    assertThat(engine.claimNext("w", LEASE)).isEmpty();
  }

  @Test
  void retryableFailureBacksOffExponentiallyWithinBudget() {
    long id = task("t", 0);
    Lease a1 = claim("w");
    engine.start(a1);
    engine.fail(a1, "timeout", true);
    assertThat(db.state(id)).isEqualTo("RETRY_WAIT");
    assertThat(leaseUntil(id)).isEqualTo(now().plusSeconds(10));
    db.clock.advance(Duration.ofSeconds(10).minus(MICRO));
    assertThat(engine.claimNext("w", LEASE)).isEmpty();
    db.clock.advance(MICRO);

    Lease a2 = claim("w");
    assertThat(a2.attempt()).isEqualTo(2);
    toValidating(a2);
    engine.fail(a2, "schema", true);
    assertThat(leaseUntil(id)).isEqualTo(now().plusSeconds(20));
    db.clock.advance(Duration.ofSeconds(20));

    Lease a3 = claim("w");
    engine.fail(a3, "x".repeat(TaskEngine.MAX_ERROR_CHARS + 1), true);
    assertThat(db.state(id)).isEqualTo("FAILED_TERMINAL");
    assertThat(leaseUntil(id)).isNull();
    assertThat(db.jdbc.sql("SELECT last_error FROM analysis_task WHERE id = ?").param(id).query(String.class).single())
        .hasSize(TaskEngine.MAX_ERROR_CHARS);
  }

  @Test
  void nonRetryableFailureIsTerminalImmediately() {
    long id = task("t", 0);
    engine.fail(claim("w"), "auth", false);
    assertThat(db.state(id)).isEqualTo("FAILED_TERMINAL");
    assertThat(db.jdbc.sql("SELECT last_error FROM analysis_task WHERE id = ?").param(id).query(String.class).single())
        .isEqualTo("auth");
    db.clock.advance(Duration.ofHours(1));
    assertThat(engine.claimNext("w", LEASE)).isEmpty();
  }

  @Test
  void checkpointSurvivesRecoveryAndIsHandedToNextAttempt() {
    long id = task("t", 0);
    Lease first = claim("w1");
    engine.start(first);
    engine.checkpoint(first, "{\"files\":5}");
    assertThatThrownBy(() -> engine.checkpoint(new Lease(id, "w2", 1, LEASE, "t", "EXTRACT", null), "{\"files\":0}"))
        .isInstanceOf(LeaseLostException.class);
    db.clock.advance(LEASE);
    engine.recoverExpiredLeases();

    Lease resumed = claim("w2");
    assertThat(resumed.checkpointJson()).isEqualTo("{\"files\":5}");
    engine.fail(resumed, "flaky", true);
    db.clock.advance(Duration.ofMinutes(1));
    assertThat(claim("w3").checkpointJson()).isEqualTo("{\"files\":5}");
  }

  @ParameterizedTest
  @ValueSource(strings = {"not json", "[1]", "\"s\"", "", "{} {}"})
  void nonObjectJsonRejected(String json) {
    task("t", 0);
    Lease lease = claim("w");
    assertThatThrownBy(() -> engine.checkpoint(lease, json)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> engine.complete(toValidatingOnce(lease), json)).isInstanceOf(IllegalArgumentException.class);
  }

  private Lease toValidatingOnce(Lease lease) {
    if (db.state(lease.taskId()).equals("LEASED")) {
      toValidating(lease);
    }
    return lease;
  }

  @Test
  void jsonSizeIsBounded() {
    String max = "{\"a\":\"" + "x".repeat(TaskEngine.MAX_JSON_CHARS - 8) + "\"}";
    assertThat(max).hasSize(TaskEngine.MAX_JSON_CHARS);
    assertThat(TaskEngine.jsonObject(max)).isSameAs(max);
    String over = "{\"a\":\"" + "x".repeat(TaskEngine.MAX_JSON_CHARS - 7) + "\"}";
    assertThatThrownBy(() -> TaskEngine.jsonObject(over)).isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("longer than");
  }

  @Test
  void claimNeverReturnsMoreThanOneRow() {
    task("a", 0);
    task("b", 0);
    Optional<Lease> lease = engine.claimNext("w", LEASE);
    assertThat(lease).isPresent();
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM analysis_task WHERE state = 'LEASED'").query(Integer.class).single())
        .isEqualTo(1);
  }

  @Test
  void deferWaitsWithReasonKeepsCheckpointAndDoesNotSpendBudget() {
    long id = task("t", 0);
    Lease a1 = claim("w");
    engine.start(a1);
    engine.checkpoint(a1, "{\"n\":1}");
    engine.defer(a1, "r".repeat(TaskEngine.MAX_REASON_CHARS + 1), Duration.ofMinutes(5));
    assertThat(db.state(id)).isEqualTo("RETRY_WAIT");
    assertThat(leaseUntil(id)).isEqualTo(now().plusMinutes(5));
    assertThat(db.jdbc.sql("SELECT deferred_reason FROM analysis_task WHERE id = ?").param(id).query(String.class)
        .single()).hasSize(TaskEngine.MAX_REASON_CHARS);
    assertThat(db.jdbc.sql("SELECT max_attempts FROM analysis_task WHERE id = ?").param(id).query(Integer.class)
        .single()).isEqualTo(a1.attempt() + 3);
    assertThatThrownBy(() -> engine.heartbeat(a1)).isInstanceOf(LeaseLostException.class);
    db.clock.advance(Duration.ofMinutes(5).minus(MICRO));
    assertThat(engine.claimNext("w", LEASE)).isEmpty();
    db.clock.advance(MICRO);
    Lease a2 = claim("w");
    assertThat(a2.attempt()).isEqualTo(2);
    assertThat(a2.checkpointJson()).isEqualTo("{\"n\":1}");
    assertThat(db.jdbc.sql("SELECT deferred_reason FROM analysis_task WHERE id = ?").param(id).query(String.class)
        .optional()).isEmpty();
  }

  @Test
  void deferStopsGrowingMaxAttemptsAtTheCeilingAndGivesTheAttemptBackInstead() {
    long id = task("t", 0);
    int ceiling = TestDb.PROPS.maxAttemptsCeiling();
    for (int i = 0; i < ceiling + 2; i++) {
      engine.defer(claim("w"), "down", Duration.ofSeconds(1));
      db.clock.advance(Duration.ofSeconds(1));
    }
    assertThat(db.state(id)).isEqualTo("RETRY_WAIT");
    assertThat(db.jdbc.sql("SELECT max_attempts FROM analysis_task WHERE id = ?").param(id).query(Integer.class)
        .single()).isEqualTo(ceiling);
    assertThat(claim("w").attempt()).isLessThanOrEqualTo(ceiling); // still claimable, still within ck_task_attempts
  }

  @Test
  void expiredFallbackRunningLeaseIsRecovered() {
    long id = task("t", 0);
    Lease lease = claim("w");
    db.jdbc.sql("UPDATE analysis_task SET state = 'FALLBACK_RUNNING' WHERE id = ?").param(id).update();
    db.clock.advance(LEASE);
    assertThat(engine.recoverExpiredLeases()).isEqualTo(1);
    assertThat(db.state(id)).isEqualTo("READY");
    assertThat(lease.attempt()).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {" ", ""})
  void deferRejectsBlankReason(String reason) {
    task("t", 0);
    Lease lease = claim("w");
    assertThatThrownBy(() -> engine.defer(lease, reason, Duration.ofSeconds(1)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void deferRejectsNonPositiveDelayAndStaleLease() {
    task("t", 0);
    Lease lease = claim("w");
    assertThatThrownBy(() -> engine.defer(lease, "r", Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
    db.clock.advance(LEASE);
    assertThatThrownBy(() -> engine.defer(lease, "r", Duration.ofSeconds(1))).isInstanceOf(LeaseLostException.class);
  }

  @Test
  void twoClaimantsSeeingTheSameCandidateYieldExactlyOneWinner() {
    long id = task("race", 0);
    TaskEngine stale = new TaskEngine(db.ds, new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.ds),
        TestDb.PROPS, db.clock) {
      @Override
      Long candidate(OffsetDateTime now) {
        return id;
      }
    };
    assertThat(stale.claimNext("w1", LEASE)).isPresent();
    assertThat(stale.claimNext("w2", LEASE)).isEmpty();
    assertThat(db.jdbc.sql("SELECT lease_owner || ':' || attempt_count FROM analysis_task WHERE id = ?").param(id)
        .query(String.class).single()).isEqualTo("w1:1");
  }
}
