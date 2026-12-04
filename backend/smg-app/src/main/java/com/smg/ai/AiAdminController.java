package com.smg.ai;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.DENIED;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.ai.AiConfigResolver.Snapshot;
import com.smg.ai.FallbackProperties.Authority;
import com.smg.audit.AuditService;
import com.smg.orchestration.WorkerProperties;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * UI-14 AI/resource administration (DRD §7.2, CR-02, D-06). Shows the effective adapter settings and records new,
 * insert-only configuration versions, each audited. A version is validated by the same rules the adapter applies at
 * startup (plain http:// for the primary only with smg.ai.qwen.allow-plaintext-http=true; for the fallback only on
 * loopback). No secret value is accepted or returned: the API key is referenced by its credential alias.
 * A saved version applies to the next AI call (AiConfigResolver, T45).
 */
@RestController
@RequestMapping("/api/v1/ai")
class AiAdminController {
  record Model(@NotBlank @Size(max = 190) String baseUrl, @NotBlank @Size(max = 128) String model,
      @Min(1) @Max(1_000_000) int maxOutputTokens, @Min(1) @Max(3600) int connectTimeoutSeconds,
      @Min(1) @Max(3600) int requestTimeoutSeconds, @Min(1) @Max(999) int maxConcurrency) {
  }

  /** The fallback is optional; its authority defaults to TRIAGE_ONLY (CR-02). */
  record Config(@Valid @NotNull Model primary, @Valid Model fallback, Authority fallbackAuthority,
      @Size(max = 100) String credentialAlias) {
    Config {
      fallbackAuthority = fallbackAuthority == null ? Authority.TRIAGE_ONLY : fallbackAuthority;
    }
  }

  record Version(long id, Config config, String createdBy, OffsetDateTime createdAt) {
  }

  record Effective(String baseUrl, String transport, String model, int maxOutputTokens, long connectTimeoutSeconds,
      long requestTimeoutSeconds) {
  }

  record Workers(int workers, double cpuMax, double heapMax) {
  }

  /** The settings in force now: version and appliedAt are null while the property settings apply. */
  record Applied(Long version, Instant appliedAt) {
  }

  /** primary/fallback are null when that adapter is not configured; both are the resolver's current settings. */
  record Overview(boolean plaintextHttpAllowed, Applied applied, Effective primary, Effective fallback,
      String fallbackAuthority, Integer fallbackMaxConcurrency, int apiSlots, Workers workers,
      List<Version> versions) {
  }

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final AuditService audit;
  private final ObjectProvider<QwenProperties> qwen;
  private final ObjectProvider<FallbackProperties> fallback;
  private final ObjectProvider<AiConfigResolver> resolver;
  private final WorkerProperties workers;
  private final boolean plaintextAllowed;

  AiAdminController(JdbcClient jdbc, PlatformTransactionManager txManager, AuditService audit,
      ObjectProvider<QwenProperties> qwen, ObjectProvider<FallbackProperties> fallback, ObjectProvider<AiConfigResolver> resolver,
      WorkerProperties workers,
      @Value("${smg.ai.qwen.allow-plaintext-http:false}") boolean plaintextAllowed) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txManager);
    this.audit = audit;
    this.qwen = qwen;
    this.fallback = fallback;
    this.resolver = resolver;
    this.workers = workers;
    this.plaintextAllowed = plaintextAllowed;
  }

  static String transport(String baseUrl) {
    return baseUrl.startsWith("http:") ? "HTTP (plaintext)" : "HTTPS";
  }

  static Effective effective(QwenProperties p) {
    return new Effective(p.baseUrl(), transport(p.baseUrl()), p.model(), p.maxOutputTokens(),
        p.connectTimeout().toSeconds(), p.requestTimeout().toSeconds());
  }

  static Effective effective(FallbackProperties p) {
    return new Effective(p.baseUrl(), transport(p.baseUrl()), p.model(), p.maxOutputTokens(),
        p.connectTimeout().toSeconds(), p.requestTimeout().toSeconds());
  }

  @GetMapping("/config")
  @PreAuthorize("hasAuthority('MANAGE_AI_CONFIG')")
  Overview overview() {
    Optional<Snapshot> now = Optional.ofNullable(resolver.getIfAvailable()).map(AiConfigResolver::applied);
    Optional<FallbackProperties> f = now.map(Snapshot::fallback).or(() -> Optional.ofNullable(fallback.getIfAvailable()));
    return new Overview(plaintextAllowed, now.map(n -> new Applied(n.version(), n.appliedAt())).orElse(new Applied(null, null)),
        now.map(Snapshot::primary).or(() -> Optional.ofNullable(qwen.getIfAvailable()))
            .map(AiAdminController::effective).orElse(null), f.map(AiAdminController::effective).orElse(null),
        f.map(p -> p.authority().name()).orElse(null), f.map(FallbackProperties::maxConcurrency).orElse(null),
        jdbc.sql("SELECT COUNT(*) FROM api_slot_lease").query(Integer.class).single(),
        new Workers(workers.workers(), workers.cpuMax(), workers.heapMax()),
        jdbc.sql("SELECT v.*, a.alias, u.username FROM ai_config_version v JOIN app_user u ON u.id = v.created_by "
            + "LEFT JOIN credential_alias a ON a.id = v.credential_alias_id ORDER BY v.id DESC")
            .query((rs, n) -> new Version(rs.getLong("id"), new Config(model(rs, "primary"),
                rs.getString("fallback_base_url") == null ? null : model(rs, "fallback"),
                Authority.valueOf(rs.getString("fallback_authority")), rs.getString("alias")),
                rs.getString("username"), rs.getObject("created_at", OffsetDateTime.class)))
            .list());
  }

  private static Model model(ResultSet rs, String prefix) throws SQLException {
    return new Model(rs.getString(prefix + "_base_url"), rs.getString(prefix + "_model"),
        rs.getInt(prefix + "_max_output"), rs.getInt(prefix + "_connect_s"), rs.getInt(prefix + "_request_s"),
        rs.getInt(prefix + "_concurrency"));
  }

  @PostMapping("/config-versions")
  @PreAuthorize("hasAuthority('MANAGE_AI_CONFIG')")
  ResponseEntity<Map<String, Long>> create(@Valid @RequestBody Config body, Authentication auth) {
    validate(body);
    requireAliasForNewHost(body, auth.getName());
    long id = tx.execute(s -> {
      Long alias = body.credentialAlias() == null || body.credentialAlias().isBlank() ? null
          : jdbc.sql("SELECT id FROM credential_alias WHERE alias = ?").param(body.credentialAlias())
              .query(Long.class).optional()
              .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown credential alias"));
      List<Object> params = new ArrayList<>(columns(body.primary()));
      params.add(alias);
      params.addAll(columns(body.fallback()));
      params.add(body.fallbackAuthority().name());
      params.add(jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(auth.getName()).query(Long.class)
          .single());
      GeneratedKeyHolder key = new GeneratedKeyHolder();
      jdbc.sql("INSERT INTO ai_config_version (primary_base_url, primary_model, primary_max_output, primary_connect_s, "
          + "primary_request_s, primary_concurrency, credential_alias_id, fallback_base_url, fallback_model, "
          + "fallback_max_output, fallback_connect_s, fallback_request_s, fallback_concurrency, fallback_authority, "
          + "created_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)").params(params).update(key, "id");
      long created = key.getKey().longValue();
      audit.record(CONFIG, "AI_CONFIG_VERSION_CREATED", SUCCESS, auth.getName(), "AI_CONFIG",
          String.valueOf(created), body.primary().model() + " at " + body.primary().baseUrl() + ", fallback authority "
              + body.fallbackAuthority());
      return created;
    });
    resolver.ifAvailable(AiConfigResolver::invalidate);
    return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", id));
  }

  /** R7 #6: the property API key is never sent to a new host; that needs its own credential alias. */
  private void requireAliasForNewHost(Config c, String actor) {
    QwenProperties base = qwen.getIfAvailable();
    boolean noAlias = c.credentialAlias() == null || c.credentialAlias().isBlank();
    if (base != null && noAlias && AiConfigResolver.otherHost(base.baseUrl(), c.primary().baseUrl())) {
      String reason = "A base URL on another host than the configured one needs a credential alias";
      audit.record(CONFIG, "AI_CONFIG_VERSION_CREATED", DENIED, actor, "AI_CONFIG", null,
          reason + ": " + c.primary().baseUrl());
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
  }

  private static List<Object> columns(Model m) {
    return m == null ? Arrays.asList(new Object[6]) : List.of(m.baseUrl(), m.model(), m.maxOutputTokens(),
        m.connectTimeoutSeconds(), m.requestTimeoutSeconds(), m.maxConcurrency());
  }

  /** The adapter's own startup rules, so a saved version is one the adapter would accept (400 with the reason). */
  private void validate(Config c) {
    Model p = c.primary();
    if (p.maxConcurrency() > 2) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Primary concurrency is limited to the 2 API slots");
    }
    try {
      new QwenProperties(p.baseUrl(), p.model(), plaintextAllowed, Duration.ofSeconds(p.connectTimeoutSeconds()),
          Duration.ofSeconds(p.requestTimeoutSeconds()), p.maxOutputTokens(), 3, Duration.ofSeconds(1),
          Duration.ofSeconds(30), 5, Duration.ofSeconds(30), Duration.ofMinutes(1), Duration.ofMinutes(2), 2, null, Duration.ofMinutes(10), null, null,
          QwenProperties.DEFAULT_CONTEXT_WINDOW, QwenProperties.DEFAULT_CONTEXT_MARGIN);
      Model f = c.fallback();
      if (f != null) {
        new FallbackProperties(f.baseUrl(), f.model(), c.fallbackAuthority(), Duration.ofSeconds(f.connectTimeoutSeconds()),
            Duration.ofSeconds(f.requestTimeoutSeconds()), f.maxOutputTokens(), f.maxConcurrency(),
            Duration.ofMinutes(1), Duration.ofMinutes(1), FallbackProperties.DEFAULT_CONTEXT_WINDOW);
      }
    } catch (IllegalArgumentException | IllegalStateException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
    }
  }
}
