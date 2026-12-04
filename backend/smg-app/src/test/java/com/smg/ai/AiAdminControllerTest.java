package com.smg.ai;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.smg.ai.AiAdminController.Config;
import com.smg.ai.AiAdminController.Effective;
import com.smg.ai.AiAdminController.Model;
import com.smg.ai.FallbackProperties.Authority;
import com.smg.audit.AuditService;
import com.smg.orchestration.WorkerProperties;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ResponseStatusException;

/** UI-14: effective settings, insert-only audited versions, the adapter's own transport rules, no secret values. */
class AiAdminControllerTest {
  static final Model PRIMARY = new Model("https://qwen.internal/v1", "qwen-2.5", 2048, 10, 120, 2);
  static final Model LOCAL = new Model("http://127.0.0.1:8080", "small", 256, 5, 300, 1);

  final AiDb db = new AiDb();
  final AuditService audit = mock(AuditService.class);
  @SuppressWarnings("unchecked")
  final ObjectProvider<QwenProperties> qwen = mock(ObjectProvider.class);
  @SuppressWarnings("unchecked")
  final ObjectProvider<FallbackProperties> fallback = mock(ObjectProvider.class);
  final AtomicInteger reads = new AtomicInteger();
  final AiConfigResolver resolver = new AiConfigResolver(AiConfigResolverTest.PRIMARY, "", null,
      () -> {
        reads.incrementAndGet();
        return Optional.empty();
      }, null, null, null, new TestClock(), Duration.ofSeconds(30));
  final ObjectProvider<AiConfigResolver> resolvers =
      new StaticListableBeanFactory(Map.of("r", resolver)).getBeanProvider(AiConfigResolver.class);
  final WorkerProperties workers = new WorkerProperties(3, Duration.ofMinutes(2), Duration.ofSeconds(2),
      Duration.ofSeconds(30), 0.8, 0.9);
  final Authentication auth = new TestingAuthenticationToken("admin", "x");
  final long admin;

  AiAdminControllerTest() {
    db.jdbc.sql("INSERT INTO app_user (username, display_name, password_hash) VALUES ('admin', 'A', 'x')").update();
    admin = db.jdbc.sql("SELECT id FROM app_user WHERE username = 'admin'").query(Long.class).single();
    db.jdbc.sql("INSERT INTO credential_alias (alias, secret_ciphertext, key_id, created_by) "
        + "VALUES ('qwen-key', X'00', 'k1', ?)").param(admin).update();
  }

  @AfterEach
  void close() {
    db.close();
  }

  AiAdminController controller(boolean plaintextAllowed) {
    return new AiAdminController(db.jdbc, db.tx, audit, qwen, fallback, resolvers, workers, plaintextAllowed);
  }

  AiAdminController controller(AiConfigResolver r) {
    return new AiAdminController(db.jdbc, db.tx, audit, qwen, fallback,
        new StaticListableBeanFactory(Map.of("r", r)).getBeanProvider(AiConfigResolver.class), workers, true);
  }

  static final QwenProperties PROPS = new QwenProperties("https://qwen.internal/", "qwen-2.5", false,
      Duration.ofSeconds(10), Duration.ofMinutes(2), 2048, 3, Duration.ofSeconds(1), Duration.ofSeconds(30), 5,
      Duration.ofSeconds(30), Duration.ofMinutes(1), Duration.ofMinutes(2), 2, null, Duration.ofMinutes(10), null,
      new QwenProperties.Store(java.nio.file.Path.of("ks.p12"), "store-pw", "PKCS12"), 235_000, 0.05);

  static void assertReason(Runnable call, String reason) {
    assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class, e -> {
      assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
      assertThat(e.getReason()).isEqualTo(reason);
    });
  }

  @Test
  void withoutAdaptersTheOverviewShowsResourcesAndNoVersions() {
    AiAdminController.Overview o = controller(false).overview();
    assertThat(o).isEqualTo(new AiAdminController.Overview(false, new AiAdminController.Applied(null, null), AiAdminController.effective(AiConfigResolverTest.PRIMARY), null, null, null, 2,
        new AiAdminController.Workers(3, 0.8, 0.9), List.of()));
  }

  @Test
  void theOverviewShowsTheEffectiveAdaptersWithoutSecrets() {
    FallbackProperties fp = new FallbackProperties("http://localhost:8080", "small",
        Authority.SEMANTIC_QUALIFIED, Duration.ofSeconds(5), Duration.ofMinutes(5), 256, 4, Duration.ofMinutes(1),
        Duration.ofMinutes(1), 16_384);
    AiAdminController.Overview o = controller(
        AiConfigResolver.of(PROPS, "key-value", fp, db.jdbc, id -> "s", audit, new TestClock(),
            Duration.ofSeconds(30))).overview();
    assertThat(o.plaintextHttpAllowed()).isTrue();
    assertThat(o.primary()).isEqualTo(new Effective("https://qwen.internal", "HTTPS", "qwen-2.5", 2048, 10, 120));
    assertThat(o.fallback()).isEqualTo(new Effective("http://localhost:8080", "HTTP (plaintext)", "small", 256, 5,
        300));
    assertThat(o.fallbackAuthority()).isEqualTo("SEMANTIC_QUALIFIED");
    assertThat(o.fallbackMaxConcurrency()).isEqualTo(4);
    assertThat(o.applied()).isEqualTo(new AiAdminController.Applied(null, null));
    assertThat(o.toString()).doesNotContain("store-pw").doesNotContain("key-value");
  }

  @Test
  void aNewVersionIsInsertOnlyAuditedAndDefaultsToTriageOnly() {
    AiAdminController c = controller(false);
    assertThat(c.create(new Config(PRIMARY, null, null, null), auth).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    long second = c.create(new Config(PRIMARY, LOCAL, Authority.SEMANTIC_QUALIFIED, "qwen-key"), auth).getBody()
        .get("id");
    c.create(new Config(PRIMARY, null, null, " "), auth);
    List<AiAdminController.Version> versions = c.overview().versions();
    assertThat(versions).hasSize(3);
    assertThat(versions.get(2).config()).isEqualTo(new Config(PRIMARY, null, Authority.TRIAGE_ONLY, null));
    assertThat(versions.get(1).id()).isEqualTo(second);
    assertThat(versions.get(1).config())
        .isEqualTo(new Config(PRIMARY, LOCAL, Authority.SEMANTIC_QUALIFIED, "qwen-key"));
    assertThat(versions.get(1).createdBy()).isEqualTo("admin");
    assertThat(versions.get(1).createdAt()).isNotNull();
    assertThat(versions.get(0).config().credentialAlias()).isNull();
    verify(audit).record(CONFIG, "AI_CONFIG_VERSION_CREATED", SUCCESS, "admin", "AI_CONFIG", String.valueOf(second),
        "qwen-2.5 at https://qwen.internal/v1, fallback authority SEMANTIC_QUALIFIED");
    verify(audit, times(3)).record(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void versionsFollowTheAdaptersTransportAndLimitRules() {
    Model http = new Model("http://qwen.internal", "qwen", 1, 1, 1, 1);
    assertReason(() -> controller(false).create(new Config(http, null, null, null), auth),
        QwenProperties.PLAINTEXT_REFUSED);
    assertThat(controller(true).create(new Config(http, null, null, null), auth).getStatusCode())
        .isEqualTo(HttpStatus.CREATED);
    Model remoteHttp = new Model("http://fallback.internal", "small", 1, 1, 1, 1);
    assertReason(() -> controller(true).create(new Config(PRIMARY, remoteHttp, null, null), auth),
        FallbackProperties.PLAINTEXT_REFUSED);
    assertReason(() -> controller(false).create(new Config(new Model("ftp://q", "m", 1, 1, 1, 1), null, null, null),
        auth), "smg.ai.qwen.base-url must be http(s)://host[:port][/path] without credentials");
    assertReason(() -> controller(false).create(new Config(new Model("https://q", "m", 1, 1, 1, 3), null, null,
        null), auth), "Primary concurrency is limited to the 2 API slots");
    assertReason(() -> controller(false).create(new Config(PRIMARY, null, null, "missing"), auth),
        "Unknown credential alias");
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM ai_config_version").query(Long.class).single()).isOne();
  }

  @Test
  void aSavedVersionMakesTheResolverReReadTheNewestRow() {
    resolver.current();
    resolver.current();
    assertThat(reads).hasValue(1);
    controller(false).create(new Config(PRIMARY, null, null, null), auth);
    resolver.current();
    assertThat(reads).hasValue(2);
  }

  @Test
  void aRejectedVersionLeavesTheResolverCached() {
    resolver.current();
    assertReason(() -> controller(false).create(new Config(PRIMARY, null, null, "missing"), auth),
        "Unknown credential alias");
    resolver.current();
    assertThat(reads).hasValue(1);
  }

  @Test
  void theOverviewShowsTheAppliedVersionNotTheStartupProperties() {
    TestClock clock = new TestClock();
    AiConfigResolver r = AiConfigResolver.of(PROPS, "key-value", null, db.jdbc, id -> "alias-secret", audit, clock,
        Duration.ofSeconds(30));
    AiAdminController c = controller(r);
    long id = c.create(new Config(new Model("https://other.internal/v1", "new-model", 10, 2, 3, 1), null, null,
        "qwen-key"), auth).getBody().get("id");
    AiAdminController.Overview o = c.overview();
    assertThat(o.applied()).isEqualTo(new AiAdminController.Applied(id, clock.instant()));
    assertThat(o.primary()).isEqualTo(new Effective("https://other.internal/v1", "HTTPS", "new-model", 10, 2, 3));
    assertThat(o.toString()).doesNotContain("alias-secret").doesNotContain("key-value");
  }

  @Test
  void anUnappliableVersionStillShowsTheLastValidSettings() {
    AiConfigResolver r = AiConfigResolver.of(PROPS, "key-value", null, db.jdbc, id -> "s", audit, new TestClock(),
        Duration.ofSeconds(30));
    db.jdbc.sql("INSERT INTO ai_config_version (primary_base_url, primary_model, primary_max_output, primary_connect_s, "
        + "primary_request_s, primary_concurrency, created_by) VALUES ('http://plain.internal', 'm', 1, 1, 1, 1, ?)")
        .param(admin).update();
    AiAdminController.Overview o = controller(r).overview();
    assertThat(o.applied()).isEqualTo(new AiAdminController.Applied(null, null));
    assertThat(o.primary().model()).isEqualTo("qwen-2.5");
  }

  @Test
  void aNewHostWithoutAnAliasIsDeniedAndAudited() {
    when(qwen.getIfAvailable()).thenReturn(PROPS);
    Model elsewhere = new Model("https://other.internal/v1", "qwen", 1, 1, 1, 1);
    assertReason(() -> controller(false).create(new Config(elsewhere, null, null, null), auth),
        "A base URL on another host than the configured one needs a credential alias");
    verify(audit).record(CONFIG, "AI_CONFIG_VERSION_CREATED", com.smg.audit.AuditService.Outcome.DENIED, "admin",
        "AI_CONFIG", null,
        "A base URL on another host than the configured one needs a credential alias: https://other.internal/v1");
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM ai_config_version").query(Long.class).single()).isZero();
    assertThat(controller(false).create(new Config(elsewhere, null, null, "qwen-key"), auth).getStatusCode())
        .isEqualTo(HttpStatus.CREATED);
    assertThat(controller(false).create(new Config(PRIMARY, null, null, null), auth).getStatusCode())
        .isEqualTo(HttpStatus.CREATED);
  }

  @Test
  void withoutAResolverTheOverviewShowsTheProperties() {
    when(qwen.getIfAvailable()).thenReturn(PROPS);
    when(fallback.getIfAvailable()).thenReturn(new FallbackProperties("http://localhost:8080", "small",
        Authority.TRIAGE_ONLY, Duration.ofSeconds(5), Duration.ofMinutes(5), 256, 4, Duration.ofMinutes(1),
        Duration.ofMinutes(1), 16_384));
    AiAdminController c = new AiAdminController(db.jdbc, db.tx, audit, qwen, fallback,
        new StaticListableBeanFactory().getBeanProvider(AiConfigResolver.class), workers, false);
    AiAdminController.Overview o = c.overview();
    assertThat(o.applied()).isEqualTo(new AiAdminController.Applied(null, null));
    assertThat(o.primary().model()).isEqualTo("qwen-2.5");
    assertThat(o.fallback().model()).isEqualTo("small");
  }
}
