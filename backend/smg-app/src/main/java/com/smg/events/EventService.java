package com.smg.events;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Read side of the outbox: replay/paging and the run status snapshot. */
@Service
public class EventService {
  /** {@code lastEventId} is read before the counts, so replaying events after it can only re-apply newer state. */
  public record RunStatus(long runId, boolean paused, long lastEventId, Map<String, Long> tasks) {
  }

  private final JdbcClient jdbc;

  EventService(DataSource dataSource) {
    this.jdbc = JdbcClient.create(dataSource);
  }

  /** Events of the run with id greater than {@code afterId}, oldest first. */
  public List<ProgressEvent> after(long runId, long afterId, int limit) {
    return jdbc.sql("SELECT id, run_id, event_type, state_json, created_at FROM progress_event "
            + "WHERE run_id = ? AND id > ? ORDER BY id FETCH FIRST ? ROWS ONLY")
        .params(runId, afterId, limit)
        .query((rs, n) -> new ProgressEvent(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
            rs.getObject(5, OffsetDateTime.class)))
        .list();
  }

  /** Highest event id so far (0 when none): where a client without Last-Event-ID starts. */
  public long lastId() {
    return jdbc.sql("SELECT COALESCE(MAX(id), 0) FROM progress_event").query(Long.class).single();
  }

  /** Empty when the run is unknown. */
  public Optional<RunStatus> status(long runId) {
    long last = lastId();
    return jdbc.sql("SELECT paused FROM run_control WHERE run_id = ?").param(runId).query(Integer.class).optional()
        .map(paused -> {
          Map<String, Long> tasks = new TreeMap<>();
          jdbc.sql("SELECT t.state, COUNT(*) FROM task_subscriber s JOIN analysis_task t ON t.id = s.task_id "
                  + "WHERE s.run_id = ? AND s.status = 'ACTIVE' GROUP BY t.state").param(runId)
              .query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2))).list()
              .forEach(e -> tasks.put(e.getKey(), e.getValue()));
          return new RunStatus(runId, paused == 1, last, tasks);
        });
  }
}
