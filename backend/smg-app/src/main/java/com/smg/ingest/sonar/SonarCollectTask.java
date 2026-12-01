package com.smg.ingest.sonar;

import com.smg.ingest.sonar.SonarModel.Coverage;
import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import com.smg.orchestration.TaskHandler;
import com.smg.orchestration.TaskSpec;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Collects the SonarQube project linked to a frozen GitLab project as an engine task (PR-F010), before attribution so
 * SONAR_AUTHOR links are derived. Capability negotiation stays in {@link SonarCollector}: an unsupported capability
 * is a coverage limitation on the result, not a failure; only an unreachable server fails (and retries) the task.
 * Collection is cursor-based, so the run window does not bound it; scoring filters by event time.
 */
@Component
public class SonarCollectTask implements TaskHandler {
  public static final String TASK_TYPE = "SONAR_COLLECT";

  private record Link(long endpointId, String sonarProjectKey) {}

  private final SonarCollector collector;
  private final JdbcClient jdbc;
  private final TaskEngine engine;
  private final JobService jobs;

  SonarCollectTask(SonarCollector collector, JdbcClient jdbc, TaskEngine engine, JobService jobs) {
    this.collector = collector;
    this.jdbc = jdbc;
    this.engine = engine;
    this.jobs = jobs;
  }

  /**
   * Subscribes the run to the collection of the Sonar project linked to {@code projectId}; empty when it has no link.
   * Runs with the same as-of instant share one task, like GitLab collection.
   */
  public Set<Long> submit(long runId, long projectId, Instant asOf) {
    return jdbc.sql("SELECT l.id FROM sonar_project_link l JOIN gitlab_project g "
        + "ON g.path_with_namespace = l.gitlab_project_ref WHERE g.id = ?").param(projectId).query(Long.class).list()
        .stream().map(link -> jobs.submitOrAttach(runId, new TaskSpec(TASK_TYPE, "sonar:" + link + ":"
            + asOf.getEpochSecond(), 0, Set.of())).taskId()).collect(Collectors.toSet());
  }

  @Override
  public String taskType() {
    return TASK_TYPE;
  }

  @Override
  public void run(Lease lease) {
    long linkId = Long.parseLong(lease.fingerprint().split(":")[1]);
    engine.start(lease);
    Link link = jdbc.sql("SELECT endpoint_id, sonar_project_key FROM sonar_project_link WHERE id = ?").param(linkId)
        .query(Link.class).single();
    try {
      List<Coverage> coverage = collector.collect(link.endpointId(), link.sonarProjectKey(), "system");
      engine.beginValidation(lease);
      engine.complete(lease, "{\"limitations\":" + coverage.stream().filter(c -> !c.status().equals("AVAILABLE")).count()
          + "}");
    } catch (ResponseStatusException e) { // negotiation failed: the server is unreachable or answered nonsense
      engine.fail(lease, e.getReason(), true);
    }
  }
}
