package com.smg.ai;

import static com.smg.ai.QwenStub.body;
import static com.smg.ai.QwenStub.fixture;
import static com.smg.ai.QwenStub.ok;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.ai.QwenException.Kind;
import com.smg.ai.QwenService.Message;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.MDC;

/** Retry/backoff, breaker, global slots and attempt history against the HTTP stub (DRD §7.3, §27.2). */
class QwenServiceTest {
  static final String KEY = "sk-SECRET-KEY";
  static final String SOURCE = "int secretSourceLine = 42;";
  static final List<Message> PROMPT = List.of(new Message("user", "Explain: " + SOURCE));

  final AiDb db = new AiDb();
  final List<Duration> sleeps = Collections.synchronizedList(new ArrayList<>());
  QwenStub stub;

  @AfterEach
  void close() {
    if (stub != null) {
      stub.close();
    }
    db.close();
  }

  QwenService service(String... more) {
    return service(sleeps::add, more);
  }

  QwenService service(Sleeper sleeper, String... more) {
    List<String> o = new ArrayList<>(List.of("base-url=" + stub.url(), "allow-plaintext-http=true",
        "retry-backoff-initial=100ms", "retry-backoff-max=1s", "slot-wait=0s"));
    o.addAll(List.of(more));
    return new QwenService(QwenPropertiesTest.bind(o.toArray(String[]::new)), KEY, db.ds, db.tx, Clock.systemUTC(),
        sleeper, () -> 0.5);
  }

  List<Map<String, Object>> attempts() {
    return db.jdbc.sql("SELECT attempt_mode, status, failure_reason, prompt_tokens, completion_tokens, request_id, "
        + "latency_ms FROM task_attempt ORDER BY id").query().listOfRows();
  }

  static Kind kindOf(Runnable r) {
    return QwenClientTest.kindOf(r);
  }

  @Test
  void retriesRetryableErrorsWithBackoffThenRecordsEveryAttempt() throws Exception {
    stub = QwenStub.http(fixture("error-503.response.json"), fixture("error-429.response.json"), ok());
    QwenService q = service();
    long task = db.task();
    long config = q.modelConfigId("p1", "s1");
    assertThat(q.chat(task, config, PROMPT).completionTokens()).isEqualTo(30);
    assertThat(stub.requests).hasValue(3);
    assertThat(sleeps).containsExactly(Duration.ofMillis(75), Duration.ofMillis(150));
    List<Map<String, Object>> rows = attempts();
    assertThat(rows).extracting(r -> r.get("STATUS")).containsExactly("RETRYABLE_ERROR", "RETRYABLE_ERROR", "SUCCEEDED");
    assertThat(rows).extracting(r -> r.get("FAILURE_REASON")).containsExactly("HTTP_RETRYABLE 503", "HTTP_RETRYABLE 429",
        null);
    assertThat(rows).extracting(r -> r.get("ATTEMPT_MODE")).containsOnly("PRIMARY");
    assertThat(rows.get(2).get("PROMPT_TOKENS")).hasToString("61");
    assertThat(rows.get(0).get("PROMPT_TOKENS")).isNull();
    String rid = (String) rows.get(0).get("REQUEST_ID");
    assertThat(rows).extracting(r -> r.get("REQUEST_ID")).containsOnly(rid);
    assertThat(stub.headers).allMatch(h -> rid.equals(h.getFirst("X-Request-Id")));
    assertThat(q.health().breaker()).isEqualTo("CLOSED");
  }

  @Test
  void givesUpAfterMaxAttempts() throws Exception {
    stub = QwenStub.http(fixture("error-500.response.json"));
    QwenService q = service("retry-max-attempts=2");
    assertThat(kindOf(() -> q.chat(db.task(), q.modelConfigId("p", "s"), PROMPT))).isEqualTo(Kind.HTTP_RETRYABLE);
    assertThat(stub.requests).hasValue(2);
    assertThat(sleeps).hasSize(1);
  }

  @ParameterizedTest
  @CsvSource({"error-400.response.json, REJECTED, CONTEXT_LENGTH 400", "error-401.response.json, REJECTED, REJECTED 401",
      "chat-response.truncated.json, TRUNCATED, TRUNCATED 200"})
  void nonRetryableFailuresAreNotRetried(String file, String status, String reason) throws Exception {
    stub = QwenStub.http(fixture(file));
    QwenService q = service("breaker-failure-threshold=1");
    assertThatThrownBy(() -> q.chat(db.task(), q.modelConfigId("p", "s"), PROMPT)).isInstanceOf(QwenException.class);
    assertThat(stub.requests).hasValue(1);
    assertThat(sleeps).isEmpty();
    assertThat(attempts()).extracting(r -> r.get("STATUS") + "/" + r.get("FAILURE_REASON"))
        .containsExactly(status + "/" + reason);
    assertThat(q.health().breaker()).isEqualTo("CLOSED");
  }

  @Test
  void openBreakerFailsFastWithoutRequests() throws Exception {
    stub = QwenStub.http(fixture("error-503.response.json"));
    QwenService q = service("breaker-failure-threshold=2", "retry-max-attempts=5");
    long task = db.task();
    long config = q.modelConfigId("p", "s");
    assertThatThrownBy(() -> q.chat(task, config, PROMPT)).isInstanceOf(PrimaryUnavailable.class);
    assertThat(stub.requests).hasValue(2);
    assertThatThrownBy(() -> q.chat(task, config, PROMPT)).isInstanceOf(PrimaryUnavailable.class);
    assertThatThrownBy(q::models).isInstanceOf(PrimaryUnavailable.class);
    assertThat(stub.requests).hasValue(2);
    assertThat(q.health().breaker()).isEqualTo("OPEN");
  }

  @Test
  void successResetsTheFailureCount() throws Exception {
    stub = QwenStub.http(fixture("error-503.response.json"), ok(), fixture("error-503.response.json"), ok());
    QwenService q = service("breaker-failure-threshold=2", "retry-max-attempts=2");
    long task = db.task();
    long config = q.modelConfigId("p", "s");
    q.chat(task, config, PROMPT);
    q.chat(task, config, PROMPT);
    assertThat(q.health().breaker()).isEqualTo("CLOSED");
  }

  @Test
  void noFreeSlotIsRetryableWithoutAttemptOrBreakerFailure() throws Exception {
    stub = QwenStub.http(ok());
    db.holdAll("CURRENT_TIMESTAMP + INTERVAL '1' HOUR");
    QwenService q = service("breaker-failure-threshold=1");
    assertThat(kindOf(() -> q.chat(db.task(), q.modelConfigId("p", "s"), PROMPT))).isEqualTo(Kind.NO_SLOT);
    assertThat(kindOf(q::models)).isEqualTo(Kind.NO_SLOT);
    assertThat(attempts()).isEmpty();
    assertThat(stub.requests).hasValue(0);
    assertThat(q.health().breaker()).isEqualTo("CLOSED");
    assertThat(q.health().slotsInUse()).isEqualTo(2);
  }

  @Test
  void neverMoreThanTwoRequestsInFlight() throws Exception {
    stub = QwenStub.http(ok().delayed(150));
    QwenService q = service(Sleeper.REAL, "slot-wait=30s");
    long task = db.task();
    long config = q.modelConfigId("p", "s");
    List<CompletableFuture<QwenService.ChatResult>> calls = IntStream.range(0, 6)
        .mapToObj(i -> CompletableFuture.supplyAsync(() -> q.chat(task, config, PROMPT))).toList();
    calls.forEach(c -> assertThat(c.join().promptTokens()).isEqualTo(61));
    assertThat(stub.requests).hasValue(6);
    assertThat(stub.maxInFlight).hasValue(2);
    assertThat(q.health().slotsInUse()).isZero();
  }

  @Test
  void modelsUsesTheBreakerAndSlots() throws Exception {
    stub = QwenStub.http(fixture("error-503.response.json"), fixture("models-list.response.json"),
        fixture("error-503.response.json"), fixture("error-400.response.json"), fixture("error-503.response.json"));
    QwenService q = service("breaker-failure-threshold=2");
    assertThat(kindOf(q::models)).isEqualTo(Kind.HTTP_RETRYABLE);
    assertThat(q.models()).containsExactly("qwen-placeholder-model");
    assertThat(kindOf(q::models)).isEqualTo(Kind.HTTP_RETRYABLE);
    assertThat(kindOf(q::models)).isEqualTo(Kind.CONTEXT_LENGTH);
    assertThat(q.health().breaker()).isEqualTo("CLOSED");
    assertThat(kindOf(q::models)).isEqualTo(Kind.HTTP_RETRYABLE);
    assertThat(q.health().breaker()).isEqualTo("OPEN");
    assertThat(q.health().slotsInUse()).isZero();
  }

  @Test
  void modelConfigRowIsCreatedOnceAndRecordsTransport() throws Exception {
    stub = QwenStub.http(ok());
    QwenService q = service();
    long id = q.modelConfigId("p1", "s1");
    assertThat(q.modelConfigId("p1", "s1")).isEqualTo(id);
    assertThat(q.modelConfigId("p2", "s1")).isNotEqualTo(id);
    assertThat(db.jdbc.sql("SELECT model_identifier || ' ' || endpoint_ref || ' ' || transport FROM model_config_version "
        + "WHERE id = ?").param(id).query(String.class).single())
        .isEqualTo("qwen-placeholder-model " + stub.url() + " HTTP");
    QwenService https = new QwenService(QwenPropertiesTest.bind(), KEY, db.ds, db.tx);
    long other = https.modelConfigId("p3", "s1");
    assertThat(db.jdbc.sql("SELECT transport FROM model_config_version WHERE id = ?").param(other).query(String.class)
        .single()).isEqualTo("HTTPS");
    assertThat(https.health()).isEqualTo(new QwenService.Health("HTTPS", "CLOSED", 0, null));
  }

  @Test
  void concurrencyIsTheVersionsButNeverMoreThanTheGlobalSlots() {
    assertThat(new QwenService(QwenPropertiesTest.bind("max-connections=1"), KEY, db.ds, db.tx).concurrency()).isOne();
    assertThat(new QwenService(QwenPropertiesTest.bind(), KEY, db.ds, db.tx).concurrency()).isEqualTo(2);
  }

  @Test
  void healthShowsPlaintextTransportAndLastLatency() throws Exception {
    stub = QwenStub.http(ok().delayed(60));
    QwenService q = service();
    assertThat(q.health()).isEqualTo(new QwenService.Health("HTTP (plaintext)", "CLOSED", 0, null));
    q.chat(db.task(), q.modelConfigId("p", "s"), PROMPT);
    assertThat(q.health().lastLatencyMs()).isGreaterThanOrEqualTo(60);
    assertThat(((Number) attempts().get(0).get("LATENCY_MS")).longValue()).isEqualTo(q.health().lastLatencyMs());
  }

  @Test
  void callerRequestIdIsPropagated() throws Exception {
    stub = QwenStub.http(ok());
    QwenService q = service();
    MDC.put("requestId", "req-abc");
    try {
      q.chat(db.task(), q.modelConfigId("p", "s"), PROMPT);
    } finally {
      MDC.remove("requestId");
    }
    assertThat(stub.headers.get(0).getFirst("X-Request-Id")).isEqualTo("req-abc");
    assertThat(attempts().get(0).get("REQUEST_ID")).isEqualTo("req-abc");
  }

  @Test
  void backoffIsExponentialCappedAndJittered() {
    Duration i = Duration.ofMillis(100);
    Duration max = Duration.ofSeconds(1);
    assertThat(QwenService.backoff(i, max, 1, 0)).isEqualTo(Duration.ofMillis(50));
    assertThat(QwenService.backoff(i, max, 1, 0.5)).isEqualTo(Duration.ofMillis(75));
    assertThat(QwenService.backoff(i, max, 2, 0.5)).isEqualTo(Duration.ofMillis(150));
    assertThat(QwenService.backoff(i, max, 5, 0)).isEqualTo(Duration.ofMillis(500));
    assertThat(QwenService.backoff(i, max, 99, 0.999)).isBetween(Duration.ofMillis(500), max);
  }

  @Test
  void realSleeperSleepsAndTurnsInterruptsIntoInterrupted() {
    long t0 = System.nanoTime();
    Sleeper.REAL.sleep(Duration.ofMillis(20));
    assertThat(System.nanoTime() - t0).isGreaterThanOrEqualTo(Duration.ofMillis(20).toNanos());
    Thread.currentThread().interrupt();
    assertThat(kindOf(() -> Sleeper.REAL.sleep(Duration.ofSeconds(5)))).isEqualTo(Kind.INTERRUPTED);
    assertThat(Thread.interrupted()).isTrue();
  }

  @Test
  void neitherKeyNorPromptReachesTheLogs() throws Exception {
    stub = QwenStub.http(fixture("error-503.response.json"), ok(), fixture("error-400.response.json"),
        fixture("models-list.response.json"));
    try (LogCapture logs = new LogCapture()) {
      QwenService q = service();
      long task = db.task();
      long config = q.modelConfigId("p", "s");
      q.chat(task, config, PROMPT);
      assertThatThrownBy(() -> q.chat(task, config, PROMPT)).isInstanceOf(QwenException.class);
      q.models();
      assertThat(logs.text()).doesNotContain(KEY).doesNotContain(SOURCE).doesNotContain("secretSourceLine");
    }
    assertThat(stub.bodies.get(0)).contains("secretSourceLine"); // the prompt did go out
  }
}
