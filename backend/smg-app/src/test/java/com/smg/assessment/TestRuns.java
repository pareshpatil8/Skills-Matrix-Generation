package com.smg.assessment;

import com.smg.audit.AuditService;
import com.smg.scoring.ScoringTask;
import java.time.Clock;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/** Test fixture: run rows are created by run start only, so tests that need a bare run id insert one here. */
public interface TestRuns {
  /**
   * Run {@code id} with its run_control row, frozen on every ACTIVE project and no developer, no window. Safe in the
   * shared test database: other classes wipe developers, so a shared-context run never references one.
   */
  static long create(JdbcClient jdbc, long id) {
    jdbc.sql("INSERT INTO assessment_run (id, scope_json, scope_key, run_type, source_cutoff, members_frozen_at) "
        + "VALUES (?, '{}', ?, 'BASELINE', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)").params(id, "test-" + id).update();
    jdbc.sql("INSERT INTO run_control (run_id) VALUES (?)").param(id).update();
    jdbc.sql("INSERT INTO run_scope_project (run_id, project_id, inclusion_reason, resolved_at) "
        + "SELECT ?, id, 'ALL_ACTIVE', CURRENT_TIMESTAMP FROM gitlab_project WHERE status = 'ACTIVE'").param(id).update();
    return id;
  }

  /** {@link #create}, plus every ACTIVE developer present as a member (own-database tests only). */
  static long scoped(JdbcClient jdbc, long id) {
    create(jdbc, id);
    jdbc.sql("INSERT INTO run_scope_developer (run_id, developer_id, inclusion_reason, resolved_at) "
        + "SELECT ?, id, 'SELECTED', CURRENT_TIMESTAMP FROM developer WHERE status = 'ACTIVE'").param(id).update();
    return id;
  }

  static ScopeFreezer freezer(JdbcClient jdbc, PlatformTransactionManager txm, Clock clock) {
    return new ScopeFreezer(jdbc, txm, clock);
  }

  /** A RunService for callers that only open RESCORE runs (no collection chain). */
  static RunService rescoreOnly(JdbcClient jdbc, PlatformTransactionManager txm, AuditService audit,
      ScoringTask scoring, Clock clock) {
    return new RunService(jdbc, txm, audit, null, null, null, null, null, scoring, clock);
  }
}
