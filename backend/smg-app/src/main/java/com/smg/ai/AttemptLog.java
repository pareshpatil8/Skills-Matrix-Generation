package com.smg.ai;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

/** model_config_version and task_attempt writes shared by the primary and the fallback adapter. */
final class AttemptLog {
  record Recorded(long id, long latencyMs) {}

  private final JdbcClient jdbc;
  private final Clock clock;

  AttemptLog(JdbcClient jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /** Id of the model_config_version row for this model and prompt/schema version (created on first use). */
  long modelConfigId(String model, String endpoint, boolean plaintext, String promptVersion, String schemaVersion) {
    try {
      jdbc.sql("INSERT INTO model_config_version (model_identifier, endpoint_ref, prompt_version, schema_version, "
              + "transport) VALUES (?, ?, ?, ?, ?)")
          .params(model, endpoint, promptVersion, schemaVersion, plaintext ? "HTTP" : "HTTPS").update();
    } catch (DuplicateKeyException e) {
      // already registered (possibly by a concurrent caller)
    }
    return jdbc.sql("SELECT id FROM model_config_version WHERE model_identifier = ? AND prompt_version = ? "
        + "AND schema_version = ?").params(model, promptVersion, schemaVersion).query(Long.class).single();
  }

  Recorded record(String mode, long taskId, long modelConfigId, String status, Integer promptTokens,
      Integer completionTokens, Instant start, String failure, String requestId) {
    long latency = Duration.between(start, clock.instant()).toMillis();
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql("INSERT INTO task_attempt (task_id, model_config_id, attempt_mode, status, prompt_tokens, "
            + "completion_tokens, latency_ms, failure_reason, request_id, started_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
        .params(taskId, modelConfigId, mode, status, promptTokens, completionTokens, latency, failure, requestId,
            OffsetDateTime.ofInstant(start, ZoneOffset.UTC))
        .update(key, "id");
    return new Recorded(key.getKey().longValue(), latency);
  }

  /** The caller's correlation id (already validated by RequestIdFilter) or a fresh one for background work. */
  static String requestId() {
    String id = MDC.get("requestId");
    return id != null ? id : UUID.randomUUID().toString();
  }
}
