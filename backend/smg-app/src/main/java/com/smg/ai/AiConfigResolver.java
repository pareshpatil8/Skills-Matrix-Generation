package com.smg.ai;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.ai.FallbackProperties.Authority;
import com.smg.audit.AuditService;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The effective AI settings (T45): the newest ai_config_version row overrides the matching properties; with no row the
 * properties apply unchanged. The result is cached and re-checked at most once per refresh interval (T47: one newest-row
 * read plus, behind a credential alias, one secret lookup, so a rotated secret or a version saved on another instance
 * applies within that bound) or after {@link #invalidate} (a save); every other call costs no query. A row is checked by the adapters' own startup rules (plaintext flag, 2 API slots, fallback qualification);
 * an invalid one is never applied: the call that finds it fails with the reason and the last valid settings stay.
 */
final class AiConfigResolver {
  /**
   * primary and apiKey are null only for a fallback-only fixed resolver, which never reads them. version and
   * appliedAt are null for the property settings.
   */
  record Snapshot(Long version, QwenProperties primary, String apiKey, int concurrency, FallbackProperties fallback,
      Instant appliedAt) {}

  record Row(long id, String primaryBaseUrl, String primaryModel, int primaryMaxOutput, int primaryConnectS,
      int primaryRequestS, int primaryConcurrency, Long credentialAliasId, String fallbackBaseUrl,
      String fallbackModel, Integer fallbackMaxOutput, Integer fallbackConnectS, Integer fallbackRequestS,
      Integer fallbackConcurrency, String fallbackAuthority) {}

  static final String SELECT = "SELECT id, primary_base_url, primary_model, primary_max_output, primary_connect_s, "
      + "primary_request_s, primary_concurrency, credential_alias_id, fallback_base_url, fallback_model, "
      + "fallback_max_output, fallback_connect_s, fallback_request_s, fallback_concurrency, fallback_authority "
      + "FROM ai_config_version ORDER BY id DESC FETCH FIRST 1 ROW ONLY";

  private static final Logger log = LoggerFactory.getLogger(AiConfigResolver.class);

  private final Supplier<Optional<Row>> newest;
  private final LongFunction<String> secrets;
  private final FallbackQualifications qualifications;
  private final AuditService audit;
  private final Clock clock;
  private final Duration refresh;
  private final Snapshot base;
  private Snapshot lastValid;
  private long rejected = -1;
  private volatile Snapshot cached;
  private volatile Instant checkAt = Instant.MIN;

  AiConfigResolver(QwenProperties primary, String apiKey, FallbackProperties fallback, Supplier<Optional<Row>> newest,
      LongFunction<String> secrets, FallbackQualifications qualifications, AuditService audit,
      Clock clock, Duration refresh) {
    this.base = new Snapshot(null, primary, apiKey, 2, fallback, null);
    this.clock = clock;
    this.refresh = refresh;
    this.lastValid = base;
    this.newest = newest;
    this.secrets = secrets;
    this.qualifications = qualifications;
    this.audit = audit;
  }

  /** The production wiring: rows from {@code jdbc}, alias secrets from {@code secrets}. */
  static AiConfigResolver of(QwenProperties primary, String apiKey, FallbackProperties fallback, JdbcClient jdbc,
      LongFunction<String> secrets, AuditService audit, Clock clock, Duration refresh) {
    return new AiConfigResolver(primary, apiKey, fallback, () -> jdbc.sql(SELECT).query(Row.class).optional(), secrets,
        new FallbackQualifications(jdbc), audit, clock, refresh);
  }

  /** Properties only: no row is ever read. */
  static AiConfigResolver fixed(QwenProperties primary, String apiKey, FallbackProperties fallback) {
    return new AiConfigResolver(primary, apiKey, fallback, Optional::empty, null, null, null, Clock.systemUTC(),
        Duration.ofDays(1));
  }

  /** True when {@code url} points at another host than {@code baseUrl}: the property API key must not follow it. */
  static boolean otherHost(String baseUrl, String url) {
    return !URI.create(url).getHost().equalsIgnoreCase(URI.create(baseUrl).getHost());
  }

  Snapshot current() {
    Snapshot s = cached;
    return s != null && clock.instant().isBefore(checkAt) ? s : load();
  }

  /** The settings in force for display: never throws, falls back to the last valid ones. */
  Snapshot applied() {
    try {
      return current();
    } catch (IllegalStateException e) {
      return lastValid();
    }
  }

  private synchronized Snapshot lastValid() {
    return lastValid;
  }

  /** The next {@link #current} re-reads the newest row. Calls already running keep the snapshot they hold. */
  synchronized void invalidate() {
    cached = null;
  }

  private synchronized Snapshot load() {
    checkAt = clock.instant().plus(refresh);
    Row r;
    try {
      r = newest.get().orElse(null);
    } catch (RuntimeException e) {
      log.warn("AI config check failed, the current settings stay: {}", e.getMessage());
      return cached = lastValid;
    }
    if (r == null || r.id() == rejected) {
      return cached = lastValid;
    }
    if (Objects.equals(lastValid.version(), r.id())) {
      return cached = rotated(r);
    }
    try {
      Snapshot s = build(r);
      lastValid = s;
      cached = s;
      log.info("AI config version {} applied: {} at {}", r.id(), s.primary().model(), s.primary().baseUrl());
      audit.record(CONFIG, "AI_CONFIG_VERSION_APPLIED", SUCCESS, null, "AI_CONFIG", String.valueOf(r.id()),
          s.primary().model() + " at " + s.primary().baseUrl());
      return s;
    } catch (RuntimeException e) {
      rejected = r.id();
      cached = lastValid;
      log.error("AI config version {} is invalid and was not applied: {}", r.id(), e.getMessage());
      throw new IllegalStateException("AI config version " + r.id() + " is invalid (" + e.getMessage() + "); "
          + (lastValid.version() == null ? "the property settings stay" : "version " + lastValid.version() + " stays"));
    }
  }

  /** The applied version, with its alias secret looked up again; an unreadable secret keeps the key in use. */
  private Snapshot rotated(Row r) {
    if (r.credentialAliasId() == null) {
      return lastValid;
    }
    try {
      String key = secrets.apply(r.credentialAliasId());
      if (!key.equals(lastValid.apiKey())) {
        lastValid = new Snapshot(lastValid.version(), lastValid.primary(), key, lastValid.concurrency(),
            lastValid.fallback(), lastValid.appliedAt());
        log.info("AI config version {}: credential alias secret rotated", r.id());
      }
    } catch (RuntimeException e) {
      log.warn("AI config version {}: credential alias secret not re-read, the key in use stays: {}", r.id(),
          e.getMessage());
    }
    return lastValid;
  }

  private Snapshot build(Row r) {
    if (r.primaryConcurrency() > 2) {
      throw new IllegalArgumentException("primary concurrency is limited to the 2 API slots");
    }
    QwenProperties b = base.primary();
    QwenProperties p = new QwenProperties(r.primaryBaseUrl(), r.primaryModel(), b.allowPlaintextHttp(),
        Duration.ofSeconds(r.primaryConnectS()), Duration.ofSeconds(r.primaryRequestS()), r.primaryMaxOutput(),
        b.retryMaxAttempts(), b.retryBackoffInitial(), b.retryBackoffMax(), b.breakerFailureThreshold(),
        b.breakerOpenDuration(), b.slotLease(), b.slotWait(), b.maxConnections(), b.slotCooldownAfterTransportError(),
        b.deferBackoffMax(), b.truststore(), b.keystore(), b.contextWindowTokens(), b.contextSafetyMargin());
    if (r.credentialAliasId() == null && otherHost(b.baseUrl(), r.primaryBaseUrl())) {
      throw new IllegalArgumentException("a base URL on another host needs a credential alias");
    }
    String key = r.credentialAliasId() == null ? base.apiKey() : secrets.apply(r.credentialAliasId());
    FallbackProperties f = fallback(r);
    if (f != null) {
      FallbackService.requireQualified(f, qualifications);
    }
    return new Snapshot(r.id(), p, key, r.primaryConcurrency(), f, clock.instant());
  }

  /** Null when no fallback is configured: a saved fallback then has no adapter to apply to. */
  private FallbackProperties fallback(Row r) {
    FallbackProperties b = base.fallback();
    Authority authority = Authority.valueOf(r.fallbackAuthority());
    if (b == null) {
      return null;
    }
    if (r.fallbackBaseUrl() == null) {
      return new FallbackProperties(b.baseUrl(), b.model(), authority, b.connectTimeout(), b.requestTimeout(),
          b.maxOutputTokens(), b.maxConcurrency(), b.concurrencyWait(), b.deferFor(), b.contextWindowTokens());
    }
    return new FallbackProperties(r.fallbackBaseUrl(), r.fallbackModel(), authority,
        Duration.ofSeconds(r.fallbackConnectS()), Duration.ofSeconds(r.fallbackRequestS()), r.fallbackMaxOutput(),
        r.fallbackConcurrency(), b.concurrencyWait(), b.deferFor(), b.contextWindowTokens());
  }
}
