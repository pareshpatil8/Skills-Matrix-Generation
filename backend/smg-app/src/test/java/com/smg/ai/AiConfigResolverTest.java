package com.smg.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.smg.ai.AiConfigResolver.Row;
import com.smg.ai.AiConfigResolver.Snapshot;
import com.smg.ai.FallbackProperties.Authority;
import com.smg.audit.AuditService;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** T45: saved versions override the properties, are cached, and are held to the startup safety rules. */
class AiConfigResolverTest {
  static final QwenProperties PRIMARY = QwenPropertiesTest.bind("model=base-model", "max-output-tokens=512");
  static final FallbackProperties FALLBACK = FallbackFixtures.props("http://localhost:8080");

  final AiDb db = new AiDb();
  final AuditService audit = mock(AuditService.class);
  final AtomicReference<Optional<Row>> newest = new AtomicReference<>(Optional.empty());
  final AtomicInteger reads = new AtomicInteger();
  final TestClock clock = new TestClock();
  final AtomicInteger secretReads = new AtomicInteger();
  final AtomicReference<String> secret = new AtomicReference<>("one");

  @AfterEach
  void close() {
    db.close();
  }

  AiConfigResolver resolver(FallbackProperties fallback) {
    return new AiConfigResolver(PRIMARY, "base-key", fallback, () -> {
      reads.incrementAndGet();
      return newest.get();
    }, id -> {
      if (id == 99) {
        throw new IllegalStateException("cannot open secret");
      }
      secretReads.incrementAndGet();
      return "alias-" + id + "-" + secret.get();
    }, new FallbackQualifications(db.jdbc), audit, clock, Duration.ofSeconds(30));
  }

  /** A valid primary-only row; tests derive variants with the with* helpers. */
  static Row row(long id) {
    return new Row(id, "https://qwen.example/v1/", "new-model", 99, 7, 77, 1, null, null, null, null, null, null, null,
        "TRIAGE_ONLY");
  }

  static Row withPrimary(Row r, String baseUrl, int concurrency) {
    return new Row(r.id(), baseUrl, r.primaryModel(), r.primaryMaxOutput(), r.primaryConnectS(),
        r.primaryRequestS(), concurrency, r.credentialAliasId(), r.fallbackBaseUrl(), r.fallbackModel(),
        r.fallbackMaxOutput(), r.fallbackConnectS(), r.fallbackRequestS(), r.fallbackConcurrency(),
        r.fallbackAuthority());
  }

  static Row withAlias(Row r, long alias) {
    return new Row(r.id(), r.primaryBaseUrl(), r.primaryModel(), r.primaryMaxOutput(), r.primaryConnectS(),
        r.primaryRequestS(), r.primaryConcurrency(), alias, r.fallbackBaseUrl(), r.fallbackModel(),
        r.fallbackMaxOutput(), r.fallbackConnectS(), r.fallbackRequestS(), r.fallbackConcurrency(),
        r.fallbackAuthority());
  }

  static Row withFallback(Row r, String baseUrl, String authority) {
    return new Row(r.id(), r.primaryBaseUrl(), r.primaryModel(), r.primaryMaxOutput(), r.primaryConnectS(),
        r.primaryRequestS(), r.primaryConcurrency(), r.credentialAliasId(), baseUrl, "new-small", 33, 4, 44, 3,
        authority);
  }

  @Test
  void withoutARowThePropertiesApplyUnchangedAndAreReadOnce() {
    AiConfigResolver r = resolver(FALLBACK);
    Snapshot s = r.current();
    assertThat(s).isEqualTo(new Snapshot(null, PRIMARY, "base-key", 2, FALLBACK, null));
    assertThat(r.current()).isSameAs(s);
    assertThat(reads).hasValue(1);
    verifyNoInteractions(audit);
  }

  @Test
  void aFixedResolverNeverReadsARow() {
    Snapshot s = AiConfigResolver.fixed(PRIMARY, "k", null).current();
    assertThat(s).isEqualTo(new Snapshot(null, PRIMARY, "k", 2, null, null));
  }

  @Test
  void theNewestRowOverridesEveryMatchingSettingAndIsAuditedOnce() {
    AiConfigResolver r = resolver(FALLBACK);
    newest.set(Optional.of(withAlias(withFallback(row(5), "http://127.0.0.1:9000", "SEMANTIC_QUALIFIED"), 7)));
    db.jdbc.sql("INSERT INTO fallback_qualification (model_identifier, sample_size, agreement, qualified_by) "
        + "VALUES ('new-small', 20, 0.95, 'admin')").update();
    Snapshot s = r.current();
    QwenProperties p = s.primary();
    assertThat(s.version()).isEqualTo(5);
    assertThat(p.baseUrl()).isEqualTo("https://qwen.example/v1");
    assertThat(p.model()).isEqualTo("new-model");
    assertThat(p.maxOutputTokens()).isEqualTo(99);
    assertThat(p.connectTimeout()).isEqualTo(Duration.ofSeconds(7));
    assertThat(p.requestTimeout()).isEqualTo(Duration.ofSeconds(77));
    assertThat(p.retryMaxAttempts()).isEqualTo(PRIMARY.retryMaxAttempts());
    assertThat(s.concurrency()).isEqualTo(1);
    assertThat(s.apiKey()).isEqualTo("alias-7-one");
    FallbackProperties f = s.fallback();
    assertThat(f.baseUrl()).isEqualTo("http://127.0.0.1:9000");
    assertThat(f.model()).isEqualTo("new-small");
    assertThat(f.maxOutputTokens()).isEqualTo(33);
    assertThat(f.connectTimeout()).isEqualTo(Duration.ofSeconds(4));
    assertThat(f.requestTimeout()).isEqualTo(Duration.ofSeconds(44));
    assertThat(f.maxConcurrency()).isEqualTo(3);
    assertThat(f.authority()).isEqualTo(Authority.SEMANTIC_QUALIFIED);
    assertThat(f.deferFor()).isEqualTo(FALLBACK.deferFor());
    r.invalidate();
    assertThat(r.current().version()).isEqualTo(5);
    verify(audit).record(com.smg.audit.AuditService.Category.CONFIG, "AI_CONFIG_VERSION_APPLIED",
        AuditService.Outcome.SUCCESS, null, "AI_CONFIG", "5", "new-model at https://qwen.example/v1");
    verify(audit, org.mockito.Mockito.times(1)).record(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void aVersionWithoutAFallbackKeepsThePropertyFallbackButTakesTheAuthority() {
    AiConfigResolver r = resolver(FALLBACK);
    db.jdbc.sql("INSERT INTO fallback_qualification (model_identifier, sample_size, agreement, qualified_by) "
        + "VALUES ('tiny-cpu-model', 20, 0.95, 'admin')").update();
    Row base = row(1);
    newest.set(Optional.of(new Row(1, base.primaryBaseUrl(), base.primaryModel(), 99, 7, 77, 2, null, null, null, null,
        null, null, null, "SEMANTIC_QUALIFIED")));
    FallbackProperties f = r.current().fallback();
    assertThat(f).isEqualTo(new FallbackProperties(FALLBACK.baseUrl(), FALLBACK.model(), Authority.SEMANTIC_QUALIFIED,
        FALLBACK.connectTimeout(), FALLBACK.requestTimeout(), FALLBACK.maxOutputTokens(), FALLBACK.maxConcurrency(),
        FALLBACK.concurrencyWait(), FALLBACK.deferFor(), FALLBACK.contextWindowTokens()));
  }

  @Test
  void aSavedFallbackIsIgnoredWhenNoFallbackAdapterIsConfigured() {
    AiConfigResolver r = resolver(null);
    newest.set(Optional.of(withFallback(row(1), "http://127.0.0.1:9000", "SEMANTIC_QUALIFIED")));
    assertThat(r.current().fallback()).isNull();
  }

  @Test
  void aLaterVersionStartsFromThePropertiesNotFromTheEarlierVersion() {
    AiConfigResolver r = resolver(FALLBACK);
    newest.set(Optional.of(withFallback(row(1), "http://127.0.0.1:9000", "TRIAGE_ONLY")));
    assertThat(r.current().fallback().baseUrl()).isEqualTo("http://127.0.0.1:9000");
    newest.set(Optional.of(withAlias(row(2), 7)));
    r.invalidate();
    Snapshot s = r.current();
    assertThat(s.fallback().baseUrl()).isEqualTo(FALLBACK.baseUrl());
    assertThat(s.apiKey()).isEqualTo("alias-7-one");
    newest.set(Optional.of(row(3)));
    r.invalidate();
    assertThat(r.current().apiKey()).isEqualTo("base-key");
  }

  @Test
  void plaintextIsRefusedAtRuntimeAndTheLastValidSettingsStay() {
    AiConfigResolver r = resolver(null);
    Snapshot first = r.current();
    newest.set(Optional.of(withPrimary(row(3), "http://qwen.plain", 1)));
    r.invalidate();
    try (LogCapture logs = new LogCapture()) {
      assertThatThrownBy(r::current).isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("AI config version 3 is invalid")
          .hasMessageContaining(QwenProperties.PLAINTEXT_REFUSED)
          .hasMessageContaining("the property settings stay");
      assertThat(logs.text()).contains("ERROR AI config version 3 is invalid and was not applied");
    }
    assertThat(r.current()).isSameAs(first);
    assertThat(reads).hasValue(2);
    verifyNoInteractions(audit);
  }

  @Test
  void plaintextIsAllowedWhenThePropertiesAllowIt() {
    QwenProperties allowing = QwenPropertiesTest.bind("allow-plaintext-http=true");
    AiConfigResolver r = new AiConfigResolver(allowing, "", null,
        () -> Optional.of(withPrimary(row(1), "http://qwen.example", 1)), null, null, audit, clock, Duration.ofSeconds(30));
    assertThat(r.current().primary().plaintext()).isTrue();
  }

  @Test
  void aVersionKeepsTheLastValidVersionWhenALaterOneIsInvalid() {
    AiConfigResolver r = resolver(null);
    newest.set(Optional.of(row(1)));
    Snapshot v1 = r.current();
    newest.set(Optional.of(withPrimary(row(2), "https://qwen.example", 3)));
    r.invalidate();
    assertThatThrownBy(r::current).hasMessageContaining("primary concurrency is limited to the 2 API slots")
        .hasMessageContaining("version 1 stays");
    assertThat(r.current()).isSameAs(v1);
  }

  @Test
  void anAliasThatCannotBeResolvedIsInvalidAndNeverLeaksIntoTheMessage() {
    AiConfigResolver r = resolver(null);
    newest.set(Optional.of(withAlias(row(1), 99)));
    assertThatThrownBy(r::current).hasMessageContaining("cannot open secret").hasMessageNotContaining("alias-99");
    assertThat(r.current().version()).isNull();
  }

  @Test
  void semanticAuthorityNeedsAStoredQualificationAtRuntimeToo() {
    AiConfigResolver r = resolver(FALLBACK);
    newest.set(Optional.of(withFallback(row(1), "http://127.0.0.1:9000", "SEMANTIC_QUALIFIED")));
    assertThatThrownBy(r::current).hasMessageContaining("needs a fallback_qualification record for model 'new-small'");
    verify(audit, never()).record(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void aRowThatIsAlreadyTheLastValidOneIsNotAppliedTwice() {
    AiConfigResolver r = resolver(null);
    newest.set(Optional.of(row(4)));
    Snapshot s = r.current();
    r.invalidate();
    assertThat(r.current()).isSameAs(s);
    verify(audit, org.mockito.Mockito.times(1)).record(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void aVersionSavedElsewhereIsPickedUpAfterTheRefreshIntervalOnly() {
    AiConfigResolver r = resolver(null);
    assertThat(r.current().version()).isNull();
    newest.set(Optional.of(row(2)));
    clock.advance(Duration.ofSeconds(29));
    assertThat(r.current().version()).isNull();
    assertThat(reads).hasValue(1);
    clock.advance(Duration.ofSeconds(1));
    Snapshot s = r.current();
    assertThat(s.version()).isEqualTo(2);
    assertThat(s.appliedAt()).isEqualTo(clock.instant());
    assertThat(r.current()).isSameAs(s);
    assertThat(reads).hasValue(2);
  }

  @Test
  void aRotatedAliasSecretIsPickedUpWithinTheIntervalWithoutANewVersion() {
    AiConfigResolver r = resolver(null);
    newest.set(Optional.of(withAlias(row(3), 7)));
    Snapshot first = r.current();
    secret.set("two");
    assertThat(r.current()).isSameAs(first);
    clock.advance(Duration.ofSeconds(30));
    Snapshot rotated = r.current();
    assertThat(rotated.apiKey()).isEqualTo("alias-7-two");
    assertThat(rotated.version()).isEqualTo(3);
    assertThat(rotated.appliedAt()).isEqualTo(first.appliedAt());
    clock.advance(Duration.ofSeconds(30));
    assertThat(r.current()).isSameAs(rotated);
    verify(audit, org.mockito.Mockito.times(1)).record(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void anUnreadableSecretAtRefreshKeepsTheKeyInUseAndAUnaliasedVersionReadsNoSecret() {
    AiConfigResolver r = resolver(null);
    newest.set(Optional.of(withAlias(row(3), 7)));
    r.current();
    newest.set(Optional.of(withAlias(row(3), 99)));
    clock.advance(Duration.ofSeconds(30));
    assertThat(r.current().apiKey()).isEqualTo("alias-7-one");
    AiConfigResolver plain = resolver(null);
    newest.set(Optional.of(row(4)));
    plain.current();
    int before = secretReads.get();
    clock.advance(Duration.ofSeconds(30));
    plain.current();
    assertThat(secretReads).hasValue(before);
  }

  @Test
  void aDatabaseErrorAtRefreshKeepsTheCurrentSettingsAndRetriesAfterTheInterval() {
    AiConfigResolver r = new AiConfigResolver(PRIMARY, "base-key", null, () -> {
      if (reads.incrementAndGet() == 2) {
        throw new IllegalStateException("db down");
      }
      return newest.get();
    }, null, new FallbackQualifications(db.jdbc), audit, clock, Duration.ofSeconds(30));
    Snapshot s = r.current();
    clock.advance(Duration.ofSeconds(30));
    assertThat(r.current()).isSameAs(s);
    newest.set(Optional.of(row(5)));
    assertThat(r.current()).isSameAs(s);
    clock.advance(Duration.ofSeconds(30));
    assertThat(r.current().version()).isEqualTo(5);
  }

  @Test
  void aRejectedVersionFailsOneCallNotEveryRefresh() {
    AiConfigResolver r = resolver(null);
    newest.set(Optional.of(withPrimary(row(3), "http://qwen.plain", 1)));
    assertThatThrownBy(r::current).isInstanceOf(IllegalStateException.class);
    clock.advance(Duration.ofSeconds(30));
    assertThat(r.current().version()).isNull();
    newest.set(Optional.of(row(4)));
    clock.advance(Duration.ofSeconds(30));
    assertThat(r.current().version()).isEqualTo(4);
  }

  @Test
  void aNewHostWithoutAnAliasNeverGetsThePropertyKey() {
    AiConfigResolver r = resolver(null);
    newest.set(Optional.of(withPrimary(row(3), "https://Evil.example/v1", 1)));
    assertThatThrownBy(r::current).hasMessageContaining("another host needs a credential alias")
        .hasMessageNotContaining("base-key");
    assertThat(r.applied().apiKey()).isEqualTo("base-key");
    newest.set(Optional.of(withAlias(withPrimary(row(4), "https://Evil.example/v1", 1), 7)));
    clock.advance(Duration.ofSeconds(30));
    assertThat(r.current().apiKey()).isEqualTo("alias-7-one");
    assertThat(AiConfigResolver.otherHost("https://QWEN.example:1/", "https://qwen.example/x")).isFalse();
  }
}
