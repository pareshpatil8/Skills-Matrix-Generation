package com.smg.webhook;

import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Inbox view for operators and scripts/env-check/verify-webhooks.sh: metadata only, never payload or headers. */
@RestController
@RequestMapping("/api/v1/sources/{id}/webhook-events")
class WebhookEventController {
  record View(long id, String eventType, String idempotencyKey, OffsetDateTime receivedAt, String processStatus,
      String processReason) {}

  private final JdbcClient jdbc;

  WebhookEventController(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /** Newest first; {@code limit} is clamped to 1..200. */
  @GetMapping
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  List<View> list(@PathVariable("id") long id, @RequestParam(name = "limit", defaultValue = "50") int limit) {
    return jdbc.sql("SELECT id, event_type, idempotency_key, received_at, process_status, process_reason FROM source_event "
            + "WHERE endpoint_id = ? ORDER BY id DESC FETCH FIRST ? ROWS ONLY")
        .params(id, Math.max(1, Math.min(200, limit))).query(View.class).list();
  }
}
