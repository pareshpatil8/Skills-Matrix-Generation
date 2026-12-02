package com.smg.assessment;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

/**
 * CR-08 run completion, derived from the run's task states (never from a client). Once every live task is terminal:
 * SUCCEEDED when all succeeded and every frozen project was fully collected; SUCCEEDED_WITH_LIMITATIONS when some work
 * succeeded but tasks or sources (GitLab collection or Sonar coverage of a frozen project) are limited; FAILED when
 * none of the run's work (tasks other than SCORE, or SCORE for a run that has nothing else) succeeded; CANCELLED
 * without live subscriptions. Open work gives QUEUED, RUNNING or WAITING_EXTERNAL; SCORE waiting for the run's own work is not an external wait.
 */
public interface RunStates {
  /** The derived state with its coverage: what failed (task types) and which sources are limited. */
  record Completion(String state, int tasks, int succeeded, Map<String, Long> failedTasks,
      List<String> limitedSources) {
    /** SUCCEEDED or SUCCEEDED_WITH_LIMITATIONS: results may be published and snapshotted. */
    public boolean complete() {
      return state.startsWith("SUCCEEDED");
    }

    public String coverageJson() {
      Map<String, Object> c = new LinkedHashMap<>();
      c.put("executionState", state);
      c.put("tasks", tasks);
      c.put("succeeded", succeeded);
      c.put("failedTasks", failedTasks);
      c.put("limitedSources", limitedSources);
      return ProfileService.JSON.writeValueAsString(c);
    }
  }

  record TaskRow(String taskType, String state, String deferredReason, String subscription) {
    boolean finished() {
      return Set.of("SUCCEEDED", "FAILED_TERMINAL", "QUARANTINED", "CANCELED").contains(state);
    }

    boolean score() {
      return taskType.equals("SCORE");
    }
  }

  /** Derives the run's state, stores it on the run and returns it with its coverage; unknown run: 404. */
  static Completion of(JdbcClient jdbc, long runId) {
    List<TaskRow> rows = jdbc.sql("SELECT t.task_type, t.state, t.deferred_reason, s.status AS subscription "
        + "FROM task_subscriber s JOIN analysis_task t ON t.id = s.task_id WHERE s.run_id = ?").param(runId)
        .query(TaskRow.class).list();
    List<String> limited = new ArrayList<>(jdbc.sql("SELECT g.path_with_namespace || ' ' || c.item || ' ' || c.status "
        + "FROM collection_coverage c JOIN run_scope_project p ON p.project_id = c.project_id "
        + "JOIN gitlab_project g ON g.id = c.project_id WHERE p.run_id = ? AND c.status <> 'COLLECTED' "
        + "ORDER BY g.path_with_namespace, c.item").param(runId).query(String.class).list());
    limited.addAll(jdbc.sql("SELECT 'sonar:' || c.project_key || ' ' || c.evidence || ' ' || c.status "
        + "FROM sonar_coverage c JOIN sonar_project_link l ON l.endpoint_id = c.endpoint_id "
        + "AND l.sonar_project_key = c.project_key JOIN run_scope_project p ON p.project_id = l.project_id "
        + "WHERE p.run_id = ? AND c.status <> 'AVAILABLE' ORDER BY c.project_key, c.evidence").param(runId)
        .query(String.class).list()); // e.g. FIX_ATTRIBUTION, DEVELOPER_COVERAGE
    List<TaskRow> live = rows.stream().filter(r -> r.subscription().equals("ACTIVE")).toList();
    Map<String, Long> failed = new TreeMap<>();
    live.stream().filter(r -> r.finished() && !r.state().equals("SUCCEEDED"))
        .forEach(r -> failed.merge(r.taskType(), 1L, Long::sum));
    int ok = (int) live.stream().filter(r -> r.state().equals("SUCCEEDED")).count();
    Completion c = new Completion(derive(rows, live, ok, limited.isEmpty()), live.size(), ok, failed, limited);
    if (jdbc.sql("UPDATE assessment_run SET execution_state = ? WHERE id = ?").params(c.state(), runId).update() == 0) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown run");
    }
    return c;
  }

  private static String derive(List<TaskRow> rows, List<TaskRow> live, int ok, boolean fullyCollected) {
    if (rows.isEmpty()) {
      return "QUEUED";
    }
    if (live.isEmpty()) {
      return "CANCELLED";
    }
    List<TaskRow> open = live.stream().filter(r -> !r.finished()).toList();
    if (!open.isEmpty()) {
      List<TaskRow> openWork = open.stream().filter(r -> !r.score()).toList();
      if (!openWork.isEmpty()
          && openWork.stream().allMatch(r -> r.deferredReason() != null && r.state().equals("RETRY_WAIT"))) {
        return "WAITING_EXTERNAL";
      }
      boolean untouched = open.size() == live.size()
          && open.stream().allMatch(r -> r.state().equals("PENDING") || r.state().equals("READY"));
      return untouched ? "QUEUED" : "RUNNING";
    }
    List<TaskRow> work = live.stream().filter(r -> !r.score()).toList();
    boolean anyWork = (work.isEmpty() ? live : work).stream().anyMatch(r -> r.state().equals("SUCCEEDED"));
    return ok == live.size() && fullyCollected ? "SUCCEEDED" : anyWork ? "SUCCEEDED_WITH_LIMITATIONS" : "FAILED";
  }
}
