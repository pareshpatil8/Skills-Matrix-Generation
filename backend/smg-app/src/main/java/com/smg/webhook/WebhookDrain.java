package com.smg.webhook;

import com.smg.assessment.RunService;
import com.smg.assessment.Selectors;
import com.smg.ingest.gitlab.GitLabDiscovery;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Inbox worker. An event is only a hint that a project changed: it is mapped to its tracked project and the existing
 * TARGETED_DELTA run for that project is started; the payload itself is never used as data. Safe on several pods: a row is claimed by a
 * compare-and-set status update, a claim older than {@code STALE} (crashed pod) can be taken over. Events of one project in
 * a batch share one submission.
 */
@Component
class WebhookDrain {
  static final int BATCH = 200;
  static final Duration STALE = Duration.ofMinutes(10);
  private static final String CLAIMABLE = "(process_status = 'RECEIVED' OR (process_status = 'PROCESSING' AND status_at < ?))";

  private record Event(long id, long endpointId, Long projectId) {}

  private record Target(long endpointId, Long projectId) {}

  private record Tracked(long id, String status) {}

  private final JdbcClient jdbc;
  private final RunService runs;
  private final GitLabDiscovery discovery;
  private final Clock clock;

  WebhookDrain(JdbcClient jdbc, RunService runs, GitLabDiscovery discovery, Clock clock) {
    this.jdbc = jdbc;
    this.runs = runs;
    this.discovery = discovery;
    this.clock = clock;
  }

  /** Returns how many events reached a final status. {@code drain-cron} "-" disables the trigger (tests). */
  @Scheduled(cron = "${smg.webhook.drain-cron:*/2 * * * * *}")
  public int drain() {
    OffsetDateTime now = now();
    OffsetDateTime staleBefore = now.minus(STALE);
    Map<Target, List<Long>> claimed = new LinkedHashMap<>();
    jdbc.sql("SELECT id, endpoint_id, external_project_id AS project_id FROM source_event WHERE " + CLAIMABLE
            + " ORDER BY id FETCH FIRST ? ROWS ONLY").params(staleBefore, BATCH).query(Event.class).list().stream()
        .filter(e -> claim(e.id(), now, staleBefore))
        .forEach(e -> claimed.computeIfAbsent(new Target(e.endpointId(), e.projectId()), k -> new java.util.ArrayList<>())
            .add(e.id()));
    Set<Long> discovered = new HashSet<>();
    claimed.forEach((t, ids) -> process(t, ids, discovered));
    return claimed.values().stream().mapToInt(List::size).sum();
  }

  /** Compare-and-set: only one pod wins a given row. */
  boolean claim(long id, OffsetDateTime now, OffsetDateTime staleBefore) {
    return jdbc.sql("UPDATE source_event SET process_status = 'PROCESSING', status_at = ? WHERE id = ? AND " + CLAIMABLE)
        .params(now, id, staleBefore).update() == 1;
  }

  /** An unknown project (new, or newly visible) triggers one discovery of its endpoint per drain. */
  private void process(Target t, List<Long> ids, Set<Long> discovered) {
    if (t.projectId() == null) {
      finish(ids, "IGNORED", "no project in payload");
      return;
    }
    List<Tracked> tracked = tracked(t);
    if (tracked.isEmpty() && discovered.add(t.endpointId())) {
      discovery.refresh(t.endpointId());
      tracked = tracked(t);
    }
    List<Long> project = tracked.stream().filter(p -> p.status().equals("ACTIVE")).map(Tracked::id).toList();
    if (project.isEmpty()) {
      finish(ids, "IGNORED", "project not tracked");
      return;
    }
    try {
      runs.start(RunService.RunType.TARGETED_DELTA, null,
          new Selectors(null, Set.of(project.get(0)), null, null, null, null, null, null, false), "webhook");
      finish(ids, "PROCESSED", ids.size() == 1 ? "delta sync submitted" : "delta sync submitted for " + ids.size() + " events");
    } catch (RuntimeException e) {
      String why = e.getClass().getSimpleName() + ": " + e.getMessage();
      finish(ids, "FAILED", why.substring(0, Math.min(200, why.length())));
    }
  }

  private List<Tracked> tracked(Target t) {
    return jdbc.sql("SELECT id, status FROM gitlab_project WHERE endpoint_id = ? AND gitlab_project_id = ?")
        .params(t.endpointId(), t.projectId()).query(Tracked.class).list();
  }

  private void finish(List<Long> ids, String status, String reason) {
    OffsetDateTime now = now();
    ids.forEach(id -> jdbc.sql("UPDATE source_event SET process_status = ?, process_reason = ?, status_at = ? WHERE id = ?")
        .params(status, reason, now, id).update());
  }

  private OffsetDateTime now() {
    return OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
  }
}
