package com.smg.orchestration;

import com.smg.audit.AuditService;
import com.smg.ingest.gitlab.GitLabCollector;
import com.smg.ingest.gitlab.GitLabDiscovery;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Targeted or full delta refresh (PR-F012, F013): discovery, then one collection task per ACTIVE project, submitted through
 * {@code submitOrAttach}. Collection resumes from the stored cursors, so a refresh never re-reads what is already
 * stored. Requests in the same minute share tasks; later ones get new tasks.
 */
@Service
public class RefreshService {
  private final JdbcClient jdbc;
  private final GitLabCollector collector;
  private final GitLabDiscovery discovery;
  private final AuditService audit;
  private final Clock clock;

  @Autowired
  public RefreshService(DataSource dataSource, GitLabCollector collector, GitLabDiscovery discovery,
      AuditService audit) {
    this(dataSource, collector, discovery, audit, Clock.systemUTC());
  }

  RefreshService(DataSource dataSource, GitLabCollector collector, GitLabDiscovery discovery, AuditService audit,
      Clock clock) {
    this.jdbc = JdbcClient.create(dataSource);
    this.collector = collector;
    this.discovery = discovery;
    this.audit = audit;
    this.clock = clock;
  }

  /**
   * Submits delta tasks for the run. {@code endpointId} (nullable) narrows to one source endpoint, {@code projectIds}
   * (may be empty) to those projects. Throws IllegalArgumentException if a project is unknown, inactive or outside
   * the endpoint, RunNotFoundException if the run does not exist. Returns the task ids; audited either way.
   */
  public List<Long> refresh(long runId, Long endpointId, Set<Long> projectIds, String actor) {
    Instant asOf = Instant.now(clock).truncatedTo(ChronoUnit.MINUTES);
    try {
      if (jdbc.sql("SELECT COUNT(*) FROM run_control WHERE run_id = ?").param(runId).query(Long.class).single() == 0) {
        throw new RunNotFoundException(runId);
      }
      discovery.refresh(endpointId); // newly visible projects join, vanished ones become MISSING
      List<Long> tasks = projects(endpointId, projectIds).stream()
          .map(project -> collector.submit(runId, project, GitLabCollector.Window.ALL, asOf)).toList();
      audit.record(AuditService.Category.JOB_CONTROL, "REFRESH", AuditService.Outcome.SUCCESS, actor, "RUN",
          String.valueOf(runId), "tasks=" + tasks.size());
      return tasks;
    } catch (IllegalArgumentException | RunNotFoundException e) {
      audit.record(AuditService.Category.JOB_CONTROL, "REFRESH", AuditService.Outcome.FAILURE, actor, "RUN",
          String.valueOf(runId), e.getMessage());
      throw e;
    }
  }

  private Set<Long> projects(Long endpointId, Set<Long> projectIds) {
    Set<Long> active = new TreeSet<>(endpointId == null
        ? jdbc.sql("SELECT id FROM gitlab_project WHERE status = 'ACTIVE'").query(Long.class).list()
        : jdbc.sql("SELECT id FROM gitlab_project WHERE status = 'ACTIVE' AND endpoint_id = ?").param(endpointId)
            .query(Long.class).list());
    if (projectIds.isEmpty()) {
      return active;
    }
    if (!active.containsAll(projectIds)) {
      throw new IllegalArgumentException("unknown, inactive or out-of-scope project among " + projectIds);
    }
    return new TreeSet<>(projectIds);
  }
}
