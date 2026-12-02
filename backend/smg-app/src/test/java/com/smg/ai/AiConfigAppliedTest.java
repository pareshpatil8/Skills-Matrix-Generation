package com.smg.ai;

import static com.smg.ai.FallbackFixtures.verdict;
import static com.smg.ai.QwenStub.ok;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.smg.ai.QwenException.Kind;
import com.smg.ai.QwenService.Message;
import com.smg.audit.AuditService;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/** T45: a saved ai_config_version reaches the very next call, with no restart and no per-call query. */
class AiConfigAppliedTest {
  static final List<Message> PROMPT = List.of(new Message("user", "hello"));

  final AiDb db = new AiDb();
  final AuditService audit = mock(AuditService.class);
  QwenStub primary;
  QwenStub other;
  long admin;

  @AfterEach
  void close() {
    for (QwenStub s : new QwenStub[] {primary, other}) {
      if (s != null) {
        s.close();
      }
    }
    db.close();
  }

  /** Inserts a version (the table is insert-only) for {@code url}; returns its id. */
  long save(String url, int concurrency, String alias, String fallbackUrl) {
    if (admin == 0) {
      db.jdbc.sql("INSERT INTO app_user (username, display_name, password_hash) VALUES ('admin', 'A', 'x')").update();
      admin = db.jdbc.sql("SELECT id FROM app_user WHERE username = 'admin'").query(Long.class).single();
      db.jdbc.sql("INSERT INTO credential_alias (alias, secret_ciphertext, key_id, created_by) "
          + "VALUES ('qwen-key', X'00', 'k1', ?)").param(admin).update();
    }
    Long aliasId = alias == null ? null
        : db.jdbc.sql("SELECT id FROM credential_alias WHERE alias = ?").param(alias).query(Long.class).single();
    db.jdbc.sql("INSERT INTO ai_config_version (primary_base_url, primary_model, primary_max_output, primary_connect_s, "
        + "primary_request_s, primary_concurrency, credential_alias_id, fallback_base_url, fallback_model, "
        + "fallback_max_output, fallback_connect_s, fallback_request_s, fallback_concurrency, created_by) "
        + "VALUES (?, 'saved-model', 77, 5, 30, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
        .params(url, concurrency, aliasId, fallbackUrl, fallbackUrl == null ? null : "saved-small",
            fallbackUrl == null ? null : 11, fallbackUrl == null ? null : 5, fallbackUrl == null ? null : 30,
            fallbackUrl == null ? null : 1, admin).update();
    return db.jdbc.sql("SELECT MAX(id) FROM ai_config_version").query(Long.class).single();
  }

  AiConfigResolver resolver(QwenProperties props, FallbackProperties fallback) {
    return AiConfigResolver.of(props, "base-key", fallback, db.jdbc, id -> "alias-secret", audit, Clock.systemUTC(),
        Duration.ofSeconds(30));
  }

  QwenProperties props(String... more) {
    String[] o = new String[more.length + 3];
    o[0] = "base-url=" + primary.url();
    o[1] = "allow-plaintext-http=true";
    o[2] = "slot-wait=0s";
    System.arraycopy(more, 0, o, 3, more.length);
    return QwenPropertiesTest.bind(o);
  }

  QwenService service(AiConfigResolver r, QwenProperties props) {
    return new QwenService(props, r, db.ds, db.tx, Clock.systemUTC(), Sleeper.REAL, () -> 0.5);
  }

  @Test
  void withoutAVersionThePropertiesApply() throws Exception {
    primary = QwenStub.http(ok());
    QwenProperties props = props("model=prop-model", "max-output-tokens=321");
    QwenService q = service(resolver(props, null), props);
    q.chat(db.task(), q.modelConfigId("p", "s"), PROMPT);
    assertThat(primary.bodies.get(0)).contains("\"prop-model\"").contains("321");
    assertThat(primary.headers.get(0).getFirst("Authorization")).isEqualTo("Bearer base-key");
  }

  @Test
  void aSavedVersionIsUsedByTheNextCallOnlyAndAudited() throws Exception {
    primary = QwenStub.http(ok());
    other = QwenStub.http(ok());
    QwenProperties props = props("model=prop-model");
    AiConfigResolver r = resolver(props, null);
    QwenService q = service(r, props);
    long cfg = q.modelConfigId("p", "s");
    long task = db.task();
    q.chat(task, cfg, PROMPT);
    long id = save(other.url(), 2, "qwen-key", null);
    q.chat(task, cfg, PROMPT); // not invalidated yet: the cached settings still apply and no row is read
    assertThat(primary.requests).hasValue(2);
    assertThat(other.requests).hasValue(0);
    r.invalidate();
    q.chat(task, cfg, PROMPT);
    q.chat(task, cfg, PROMPT);
    assertThat(primary.requests).hasValue(2);
    assertThat(other.requests).hasValue(2);
    assertThat(other.bodies.get(0)).contains("\"saved-model\"").contains("77");
    assertThat(other.headers.get(0).getFirst("Authorization")).isEqualTo("Bearer alias-secret");
    assertThat(q.modelConfigId("p", "s")).isNotEqualTo(cfg);
    verify(audit).record(AuditService.Category.CONFIG, "AI_CONFIG_VERSION_APPLIED", AuditService.Outcome.SUCCESS, null,
        "AI_CONFIG", String.valueOf(id), "saved-model at " + other.url());
  }

  @Test
  void aVersionWithoutAnAliasKeepsThePropertyKey() throws Exception {
    primary = QwenStub.http(ok());
    QwenProperties props = props();
    save(primary.url(), 2, null, null);
    QwenService q = service(resolver(props, null), props);
    q.chat(db.task(), q.modelConfigId("p", "s"), PROMPT);
    assertThat(primary.headers.get(0).getFirst("Authorization")).isEqualTo("Bearer base-key");
    assertThat(primary.bodies.get(0)).contains("saved-model");
  }

  @Test
  void aSavedConcurrencyOfOneIsEnforcedAndItsPermitIsAlwaysReturned() throws Exception {
    primary = QwenStub.http(ok().delayed(300));
    QwenProperties props = props();
    save(primary.url(), 1, null, null);
    QwenService q = service(resolver(props, null), props);
    long cfg = q.modelConfigId("p", "s");
    long t1 = db.task();
    long t2 = db.task();
    CompletableFuture<QwenService.ChatResult> first = CompletableFuture.supplyAsync(() -> q.chat(t1, cfg, PROMPT));
    while (primary.inFlight.get() == 0) {
      Thread.sleep(5);
    }
    assertThatThrownBy(() -> q.chat(t2, cfg, PROMPT)).isInstanceOfSatisfying(QwenException.class,
        e -> assertThat(e.kind()).isEqualTo(Kind.NO_SLOT));
    first.get();
    assertThat(primary.maxInFlight).hasValue(1);
    db.holdAll("TIMESTAMP '2999-01-01 00:00:00+00:00'"); // both global slots taken by someone else
    assertThatThrownBy(() -> q.chat(t2, cfg, PROMPT)).isInstanceOfSatisfying(QwenException.class,
        e -> assertThat(e.kind()).isEqualTo(Kind.NO_SLOT));
    db.jdbc.sql("UPDATE api_slot_lease SET holder = NULL, lease_until = NULL").update();
    assertThat(q.chat(t2, cfg, PROMPT).completionTokens()).isEqualTo(30); // the permit came back both times
  }

  @Test
  void interruptedWhileWaitingForTheVersionsPermit() throws Exception {
    primary = QwenStub.http(ok());
    QwenProperties props = props("slot-wait=5s");
    QwenService q = service(resolver(props, null), props);
    long cfg = q.modelConfigId("p", "s");
    long task = db.task();
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> q.chat(task, cfg, PROMPT)).isInstanceOfSatisfying(QwenException.class,
          e -> assertThat(e.kind()).isEqualTo(Kind.INTERRUPTED));
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void anInvalidSavedVersionFailsTheCallOnceAndTheLastValidSettingsKeepServing() throws Exception {
    primary = QwenStub.http(ok());
    QwenProperties props = props();
    AiConfigResolver r = resolver(props, null);
    QwenService q = service(r, props);
    long cfg = q.modelConfigId("p", "s");
    long task = db.task();
    q.chat(task, cfg, PROMPT);
    save("ftp://bad.example", 2, null, null);
    r.invalidate();
    assertThatThrownBy(() -> q.chat(task, cfg, PROMPT)).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("AI config version").hasMessageContaining("base-url must be http(s)");
    assertThat(q.chat(task, cfg, PROMPT).completionTokens()).isEqualTo(30);
    assertThat(primary.requests).hasValue(2);
  }

  @Test
  void aSavedFallbackIsUsedByTheNextTriageAndChangesTheAuthority() throws Exception {
    primary = QwenStub.http(ok());
    other = QwenStub.http(verdict("SKIP"));
    QwenStub first = QwenStub.http(verdict("LOW_VALUE"));
    try {
      JdbcClient jdbc = db.jdbc;
      FallbackProperties fb = FallbackFixtures.props(first.url());
      AiConfigResolver r = resolver(props(), fb);
      FallbackService s = new FallbackService(fb, r, "", jdbc, Clock.systemUTC(), new FallbackQualifications(jdbc),
          new FallbackRecheck(jdbc));
      long task = db.task();
      long cfg = s.modelConfigId("p", "s");
      assertThat(s.triage(task, cfg, "x").verdict()).isEqualTo(TriageVerdict.LOW_VALUE);
      assertThat(s.authority()).isEqualTo(FallbackProperties.Authority.TRIAGE_ONLY);
      save(primary.url(), 2, null, other.url());
      r.invalidate();
      assertThat(s.triage(task, cfg, "x").verdict()).isEqualTo(TriageVerdict.SKIP);
      assertThat(other.bodies.get(0)).contains("saved-small").contains("11");
      assertThat(first.requests).hasValue(1);
      assertThat(s.modelConfigId("p", "s")).isNotEqualTo(cfg);
      assertThatThrownBy(() -> s.complete(task, cfg, PROMPT)).isInstanceOf(IllegalStateException.class);
    } finally {
      first.close();
    }
  }

  @Test
  void theResolverReadsTheNewestOfSeveralRows() throws Exception {
    primary = QwenStub.http(ok());
    save("https://old.example", 2, null, null);
    long newest = save(primary.url(), 2, null, null);
    AiConfigResolver r = resolver(props(), null);
    assertThat(Optional.of(r.current().version())).contains(newest);
  }

  @Test
  void twoInstancesSharingOneDatabaseBothApplyASaveAndARotationWithinTheInterval() throws Exception {
    primary = QwenStub.http(ok());
    other = QwenStub.http(ok());
    QwenProperties props = props();
    TestClock clock = new TestClock();
    java.util.concurrent.atomic.AtomicReference<String> secret = new java.util.concurrent.atomic.AtomicReference<>("s1");
    AiConfigResolver a = AiConfigResolver.of(props, "base-key", null, db.jdbc, id -> secret.get(), audit, clock,
        Duration.ofSeconds(30));
    AiConfigResolver b = AiConfigResolver.of(props, "base-key", null, db.jdbc, id -> secret.get(), audit, clock,
        Duration.ofSeconds(30));
    assertThat(a.current().version()).isNull();
    assertThat(b.current().version()).isNull();
    long id = save(other.url(), 2, "qwen-key", null);
    a.invalidate(); // the saving instance
    assertThat(a.current().version()).isEqualTo(id);
    assertThat(b.current().version()).isNull();
    clock.advance(Duration.ofSeconds(30));
    assertThat(b.current().version()).isEqualTo(id);
    assertThat(b.current().apiKey()).isEqualTo("s1");
    secret.set("s2");
    clock.advance(Duration.ofSeconds(30));
    assertThat(a.current().apiKey()).isEqualTo("s2");
    assertThat(b.current().apiKey()).isEqualTo("s2");
  }
}
