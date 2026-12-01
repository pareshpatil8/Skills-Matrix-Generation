package com.smg.webhook;

import static com.smg.audit.AuditService.Category.SECURITY;
import static com.smg.audit.AuditService.Outcome.DENIED;

import com.smg.audit.AuditService;
import com.smg.ingest.gitlab.GitLabCollector;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Acknowledgement path (threat row 9, U-02 p95 at most 1 s): scheme, rate limit, secret, event allow-list, size and
 * JSON checks, then one insert. No GitLab call and no other work on the request thread; the drain does the rest.
 */
@Service
class WebhookReceiver {
  enum Outcome {
    ACCEPTED(HttpStatus.ACCEPTED), IGNORED(HttpStatus.ACCEPTED), DUPLICATE(HttpStatus.OK);

    final HttpStatus status;

    Outcome(HttpStatus status) {
      this.status = status;
    }
  }

  /** The 7 supported families by X-Gitlab-Event value. */
  static final Map<String, String> FAMILIES = Map.of("Push Hook", "PUSH", "Tag Push Hook", "TAG_PUSH",
      "Merge Request Hook", "MERGE_REQUEST", "Note Hook", "NOTE", "Pipeline Hook", "PIPELINE", "Job Hook", "JOB",
      "System Hook", "SYSTEM");
  /** Everything else (above all X-Gitlab-Token) is dropped before storage. */
  static final List<String> KEPT_HEADERS = List.of("Content-Type", "User-Agent", "X-Gitlab-Event", "X-Gitlab-Instance",
      "X-Gitlab-Event-UUID", "X-Gitlab-Webhook-UUID", "Idempotency-Key");
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final JdbcClient jdbc;
  private final WebhookSecrets secrets;
  private final WebhookLimiter limiter;
  private final AuditService audit;
  private final Clock clock;
  private final boolean allowPlaintext;
  private final int maxBody;

  WebhookReceiver(JdbcClient jdbc, WebhookSecrets secrets, WebhookLimiter limiter, AuditService audit, Clock clock,
      @Value("${smg.sources.allow-plaintext-http:false}") boolean allowPlaintext,
      @Value("${smg.webhook.max-body-bytes:1048576}") int maxBody) {
    this.jdbc = jdbc;
    this.secrets = secrets;
    this.limiter = limiter;
    this.audit = audit;
    this.clock = clock;
    this.allowPlaintext = allowPlaintext;
    this.maxBody = maxBody;
  }

  Outcome receive(long endpointId, HttpServletRequest req) throws IOException {
    if (!req.isSecure() && !allowPlaintext) { // GitLab sends the secret in clear text: https only
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "HTTPS is required");
    }
    if (!limiter.allow(endpointId)) {
      throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many requests");
    }
    authenticate(endpointId, req.getHeader("X-Gitlab-Token"));
    String header = req.getHeader("X-Gitlab-Event");
    String event = header == null ? null : FAMILIES.get(header);
    if (event == null) {
      return Outcome.IGNORED;
    }
    byte[] raw = req.getInputStream().readNBytes(maxBody + 1);
    if (raw.length > maxBody) {
      throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Body too large");
    }
    String body = new String(raw, StandardCharsets.UTF_8);
    Long project = projectId(body);
    String key = key(req, body);
    Map<String, String> kept = new LinkedHashMap<>();
    KEPT_HEADERS.forEach(h -> {
      if (req.getHeader(h) != null) {
        kept.put(h, req.getHeader(h));
      }
    });
    OffsetDateTime now = OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
    try {
      jdbc.sql("INSERT INTO source_event (endpoint_id, idempotency_key, event_type, external_project_id, received_at, "
              + "headers_json, payload_json, status_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
          .params(endpointId, key, event, project, now, JSON.writeValueAsString(kept), body, now).update();
    } catch (DuplicateKeyException e) {
      return Outcome.DUPLICATE;
    }
    return Outcome.ACCEPTED;
  }

  private void authenticate(long endpointId, String token) {
    boolean ok = token != null && secrets.secretOf(endpointId)
        .map(s -> MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), s.getBytes(StandardCharsets.UTF_8)))
        .orElse(false);
    if (!ok) { // unknown endpoint, no secret and wrong token look the same; the token is never logged or audited
      audit.record(SECURITY, "WEBHOOK_REJECTED", DENIED, null, "ENDPOINT", String.valueOf(endpointId), "invalid token");
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid webhook credentials");
    }
  }

  /** Body must be a JSON object; the GitLab project id sits in project.id or project_id (system hooks, job hooks). */
  private static Long projectId(String body) {
    JsonNode root;
    try {
      root = JSON.readTree(body);
    } catch (JacksonException e) {
      throw badBody();
    }
    if (!root.isObject()) {
      throw badBody();
    }
    JsonNode id = root.path("project").path("id");
    if (!id.isIntegralNumber()) {
      id = root.path("project_id");
    }
    return id.isIntegralNumber() ? id.asLong() : null;
  }

  private static ResponseStatusException badBody() {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Body must be a JSON object");
  }

  /** Idempotency-Key, else X-Gitlab-Event-UUID, else SHA-256 of the body. */
  private static String key(HttpServletRequest req, String body) {
    String key = req.getHeader("Idempotency-Key");
    if (key == null || key.isBlank()) {
      key = req.getHeader("X-Gitlab-Event-UUID");
    }
    if (key == null || key.isBlank()) {
      return GitLabCollector.digest("SHA-256", body);
    }
    if (key.length() > 128) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency key too long");
    }
    return key;
  }
}
