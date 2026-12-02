package com.smg.audit;

import jakarta.servlet.http.HttpServletRequest;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Append-only audit log (PR-F038, DEC-006). The only operations are {@link #record} and {@link #query}: there is no
 * update or delete path, and the runtime DB user only has SELECT, INSERT on audit_event (smg-db README).
 */
@Service
public class AuditService {
  public enum Category { SECURITY, CONFIG, JOB_CONTROL, EXPORT, RATING }

  public enum Outcome { SUCCESS, DENIED, FAILURE }

  public record Event(long id, OffsetDateTime occurredAt, String category, String action, String outcome,
      String actorName, String targetType, String targetId, String reason, String correlationId,
      String clientAddress) {}

  public record Filter(String category, String action, String outcome, String actor, OffsetDateTime from,
      OffsetDateTime to) {}

  public record Page(List<Event> items, long total, int page, int size) {}

  private static final String COLUMNS = "id, occurred_at, category, action, outcome, actor_name, target_type, "
      + "target_id, reason, correlation_id, client_address";

  private final JdbcClient jdbc;

  AuditService(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Appends one event. {@code actor} is a username (null = system or anonymous); the user id is resolved from it.
   * Correlation id and client address come from the current request, when there is one.
   */
  public void record(Category category, String action, Outcome outcome, String actor, String targetType,
      String targetId, String reason) {
    ServletRequestAttributes attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
    String client = attrs == null ? null : attrs.getRequest().getRemoteAddr();
    jdbc.sql("INSERT INTO audit_event (category, action, outcome, actor_user_id, actor_name, target_type, target_id, "
            + "reason, correlation_id, client_address) "
            + "VALUES (?, ?, ?, (SELECT id FROM app_user WHERE username = ?), ?, ?, ?, ?, ?, ?)")
        .params(category.name(), action, outcome.name(), actor, cut(actor, 100), targetType, cut(targetId, 128),
            cut(reason, 400), MDC.get("requestId"), client)
        .update();
  }

  /** Newest first. Null filter fields match everything; {@code from} is inclusive, {@code to} exclusive. */
  public Page query(Filter f, int page, int size) {
    StringBuilder where = new StringBuilder(" WHERE 1 = 1");
    List<Object> params = new ArrayList<>();
    and(where, params, " AND category = ?", f.category());
    and(where, params, " AND action = ?", f.action());
    and(where, params, " AND outcome = ?", f.outcome());
    and(where, params, " AND actor_name = ?", f.actor());
    and(where, params, " AND occurred_at >= ?", f.from());
    and(where, params, " AND occurred_at < ?", f.to());
    long total = jdbc.sql("SELECT COUNT(*) FROM audit_event" + where).params(params).query(Long.class).single();
    params.add((long) page * size);
    params.add(size);
    List<Event> items = jdbc.sql("SELECT " + COLUMNS + " FROM audit_event" + where
            + " ORDER BY id DESC OFFSET ? ROWS FETCH NEXT ? ROWS ONLY")
        .params(params).query(Event.class).list();
    return new Page(items, total, page, size);
  }

  private static void and(StringBuilder where, List<Object> params, String clause, Object value) {
    if (value != null) {
      where.append(clause);
      params.add(value);
    }
  }

  private static String cut(String s, int max) {
    return s == null ? null : s.substring(0, Math.min(max, s.length()));
  }
}
