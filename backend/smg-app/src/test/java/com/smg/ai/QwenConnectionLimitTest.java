package com.smg.ai;

import static com.smg.ai.ConnectionLimitedQwen.Action.BUSY;
import static com.smg.ai.ConnectionLimitedQwen.Action.DROP;
import static com.smg.ai.ConnectionLimitedQwen.Action.HANG;
import static com.smg.ai.ConnectionLimitedQwen.Action.OK;
import static org.assertj.core.api.Assertions.assertThat;

import com.smg.ai.QwenException.Kind;
import com.smg.ai.QwenService.Message;
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import java.net.Socket;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/** T51: the Qwen server takes at most 2 connections; transport loss cools a slot down; outages never fail a task. */
class QwenConnectionLimitTest {
  static final List<Message> PROMPT = List.of(new Message("user", "x"));

  final AiDb db = new AiDb();
  final TestClock clock = new TestClock();
  ConnectionLimitedQwen qwen;

  @AfterEach
  void close() throws Exception {
    qwen.close();
    db.close();
  }

  QwenService service(java.time.Clock c, Sleeper sleeper, String... more) {
    List<String> o = new ArrayList<>(List.of("base-url=" + qwen.url(), "allow-plaintext-http=true",
        "retry-max-attempts=1", "breaker-failure-threshold=99", "slot-wait=0s"));
    o.addAll(List.of(more));
    return new QwenService(QwenPropertiesTest.bind(o.toArray(String[]::new)), "", db.ds, db.tx, c, sleeper, () -> 0.5);
  }

  String holder(int slot) {
    return db.jdbc.sql("SELECT holder FROM api_slot_lease WHERE slot_no = ?").param(slot).query(String.class).optional()
        .orElse(null);
  }

  @Test
  void theFakeServerRefusesAThirdConnection() throws Exception {
    qwen = new ConnectionLimitedQwen(2, Duration.ofMillis(50), 0, OK);
    try (Socket a = new Socket("127.0.0.1", port()); Socket b = new Socket("127.0.0.1", port())) {
      while (qwen.open() < 2) {
        Sleeper.REAL.sleep(Duration.ofMillis(10)); // both admitted before the third connects
      }
      Socket c = new Socket("127.0.0.1", port());
      assertThat(c.getInputStream().read()).isEqualTo(-1); // closed by the server
      assertThat(qwen.refused).hasValue(1);
      assertThat(qwen.maxOpen()).isEqualTo(2);
      c.close();
    }
  }

  int port() {
    return Integer.parseInt(qwen.url().substring(qwen.url().lastIndexOf(':') + 1));
  }

  @Test
  void twoInstancesOnOneDatabaseNeverOpenAThirdConnection() throws Exception {
    qwen = new ConnectionLimitedQwen(2, Duration.ofSeconds(5), 100, OK);
    QwenService a = service(java.time.Clock.systemUTC(), Sleeper.REAL, "slot-wait=60s");
    QwenService b = service(java.time.Clock.systemUTC(), Sleeper.REAL, "slot-wait=60s");
    long task = db.task();
    long config = a.modelConfigId("p", "s");
    List<CompletableFuture<QwenService.ChatResult>> calls = Stream.of(a, b)
        .flatMap(q -> IntStream.range(0, 4).mapToObj(i -> CompletableFuture.supplyAsync(() -> q.chat(task, config,
            PROMPT)))).toList();
    calls.forEach(c -> assertThat(c.join().promptTokens()).isEqualTo(61));
    a.models(); // the models listing holds a slot too (the fake answers it with a chat body: no ids)
    assertThat(qwen.requests).hasValue(9);
    assertThat(qwen.refused).hasValue(0);
    assertThat(qwen.maxOpen()).isLessThanOrEqualTo(2);
    assertThat(a.health().slotsInUse()).isZero();
  }

  @Test
  void aDroppedConnectionKeepsItsSlotForTheCoolDown() throws Exception {
    qwen = new ConnectionLimitedQwen(2, Duration.ZERO, 0, DROP, OK);
    QwenService q = service(clock, d -> { }, "slot-cooldown-after-transport-error=30s", "max-connections=1");
    long config = q.modelConfigId("p", "s");
    assertThat(QwenServiceTest.kindOf(() -> q.chat(db.task(), config, PROMPT))).isEqualTo(Kind.IO_ERROR);
    assertThat(holder(1)).isEqualTo("transport-cooldown");
    assertThat(q.health().slotsInUse()).isEqualTo(1);
    assertThat(QwenServiceTest.kindOf(() -> q.chat(db.task(), config, PROMPT))).isEqualTo(Kind.NO_SLOT);
    assertThat(qwen.requests).hasValue(1);
    clock.advance(Duration.ofSeconds(31));
    assertThat(q.chat(db.task(), config, PROMPT).promptTokens()).isEqualTo(61);
    assertThat(holder(1)).isNull();
  }

  @Test
  void aTimeoutKeepsTheSlotForTheRequestTimeoutByDefault() throws Exception {
    qwen = new ConnectionLimitedQwen(2, Duration.ZERO, 0, HANG);
    QwenService q = service(clock, d -> { }, "request-timeout=300ms");
    assertThat(QwenServiceTest.kindOf(() -> q.models())).isEqualTo(Kind.TIMEOUT);
    assertThat(holder(1)).isEqualTo("transport-cooldown");
    assertThat(db.jdbc.sql("SELECT lease_until FROM api_slot_lease WHERE slot_no = 1").query(OffsetDateTime.class)
        .single().toInstant()).isEqualTo(clock.now.plusMillis(300));
  }

  @Test
  void anInterruptedCallKeepsItsSlotForTheCoolDown() throws Exception {
    qwen = new ConnectionLimitedQwen(2, Duration.ZERO, 0, HANG);
    QwenService q = service(clock, d -> { }, "request-timeout=30s", "slot-cooldown-after-transport-error=30s",
        "max-connections=1");
    long config = q.modelConfigId("p", "s");
    Thread caller = Thread.currentThread();
    Thread interrupter = Thread.ofPlatform().start(() -> {
      while (qwen.requests.get() == 0) {
        Thread.onSpinWait();
      }
      caller.interrupt();
    });
    try {
      assertThat(QwenServiceTest.kindOf(() -> q.chat(db.task(), config, PROMPT))).isEqualTo(Kind.INTERRUPTED);
    } finally {
      interrupter.join();
      Thread.interrupted();
    }
    assertThat(holder(1)).isEqualTo("transport-cooldown");
    assertThat(QwenServiceTest.kindOf(() -> q.chat(db.task(), config, PROMPT))).isEqualTo(Kind.NO_SLOT);
  }

  @Test
  void anHttpErrorFreesTheSlotAtOnce() throws Exception {
    qwen = new ConnectionLimitedQwen(2, Duration.ZERO, 0, BUSY);
    QwenService q = service(clock, d -> { });
    assertThat(QwenServiceTest.kindOf(() -> q.models())).isEqualTo(Kind.HTTP_RETRYABLE);
    assertThat(q.health().slotsInUse()).isZero();
  }

  @Test
  void deferralsBackOffUpToTheCap() throws Exception {
    qwen = new ConnectionLimitedQwen(2, Duration.ZERO, 0, OK);
    QwenService q = service(clock, d -> { }, "defer-backoff-max=5m");
    assertThat(Stream.of(1, 2, 3, 4, 30).map(n -> q.deferFor(Duration.ofMinutes(1), n)))
        .containsExactly(Duration.ofMinutes(1), Duration.ofMinutes(2), Duration.ofMinutes(4), Duration.ofMinutes(5),
            Duration.ofMinutes(5));
  }

  @Test
  void aTaskSurvivesManyConsecutiveNetworkFailuresAndCompletesOnRecovery() throws Exception {
    int failures = 25; // beyond the orchestration max-attempts ceiling
    qwen = new ConnectionLimitedQwen(2, Duration.ZERO, 0, Stream.concat(
        Collections.nCopies(failures, DROP).stream(), Stream.of(OK)).toArray(ConnectionLimitedQwen.Action[]::new));
    QwenService primary = service(clock, d -> { }, "slot-cooldown-after-transport-error=1s");
    TaskEngine engine = EngineFixture.engine(db.ds, clock);
    JdbcClient jdbc = JdbcClient.create(db.ds);
    FallbackProperties fp = FallbackFixtures.props(qwen.url(), "authority=TRIAGE_ONLY");
    FallbackRouter router = new FallbackRouter(primary, new FallbackService(fp, "", jdbc, clock,
        new FallbackQualifications(jdbc), new FallbackRecheck(jdbc)), engine, new FallbackRecheck(jdbc), fp, clock);
    long config = primary.modelConfigId("p", "s");
    long id = engine.create("analyze:1", "ANALYZE", 0, Set.of());
    List<Duration> waits = new ArrayList<>();
    for (int i = 0; i < failures; i++) {
      Lease lease = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
      engine.start(lease);
      assertThat(router.semantic(lease, config, 0, PROMPT, "{}")).isEmpty();
      OffsetDateTime until = jdbc.sql("SELECT lease_until FROM analysis_task WHERE id = ?").param(id)
          .query(OffsetDateTime.class).single();
      waits.add(Duration.between(clock.now, until.toInstant()));
      clock.advance(Duration.ofMinutes(10));
    }
    assertThat(waits.subList(0, 5)).containsExactly(Duration.ofMinutes(1), Duration.ofMinutes(2),
        Duration.ofMinutes(4), Duration.ofMinutes(8), Duration.ofMinutes(10));
    assertThat(waits.subList(5, failures)).containsOnly(Duration.ofMinutes(10));
    Lease lease = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    engine.start(lease);
    assertThat(router.semantic(lease, config, 0, PROMPT, "{}")).isPresent();
    engine.beginValidation(lease);
    engine.complete(lease, "{}");
    assertThat(jdbc.sql("SELECT state FROM analysis_task WHERE id = ?").param(id).query(String.class).single())
        .isEqualTo("SUCCEEDED");
    assertThat(qwen.requests).hasValue(failures + 1);
  }
}
