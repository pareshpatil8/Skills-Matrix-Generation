package com.smg.assessment;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Second freeze step of a dynamic developer scope (AT-02, AT-03): once the run's collection and attribution are done,
 * the canonical developers credited on source versions of its frozen projects inside its window become its members
 * (CONTRIBUTOR_IN_SCOPE), minus exclusions. Runs once per run; later contributors never enter it.
 */
@Component
public class ScopeFreezer {
  private record Run(String scopeJson, OffsetDateTime membersFrozenAt) {
  }

  private static final String CONTRIBUTORS = "SELECT DISTINCT COALESCE(d.merged_into_id, d.id) FROM contribution_link l "
      + "JOIN developer d ON d.id = l.developer_id JOIN source_object_version v ON v.id = l.object_version_id "
      + "JOIN source_object o ON o.id = v.source_object_id JOIN assessment_run r ON r.id = ? "
      + "JOIN run_scope_project p ON p.run_id = r.id AND p.project_id = o.project_id "
      + "WHERE v.event_time <= r.source_cutoff AND (r.window_from IS NULL OR v.event_time >= r.window_from)";

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final Clock clock;

  ScopeFreezer(JdbcClient jdbc, PlatformTransactionManager txManager, Clock clock) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txManager);
    this.clock = clock;
  }

  /** Freezes the run's contributors unless its members are already final. */
  public void freezeContributors(long runId) {
    tx.executeWithoutResult(s -> {
      Run run = jdbc.sql("SELECT scope_json, members_frozen_at FROM assessment_run WHERE id = ? FOR UPDATE")
          .param(runId).query(Run.class).single();
      if (run.membersFrozenAt() != null) {
        return;
      }
      OffsetDateTime now = OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
      Set<Long> excluded = RunService.read(run.scopeJson()).excludeDevelopers();
      List<Long> members = jdbc.sql(CONTRIBUTORS).param(runId).query(Long.class).list().stream()
          .filter(d -> !excluded.contains(d)).toList();
      members.forEach(d -> jdbc.sql("INSERT INTO run_scope_developer (run_id, developer_id, inclusion_reason, "
          + "resolved_at) VALUES (?, ?, 'CONTRIBUTOR_IN_SCOPE', ?)").params(runId, d, now).update());
      jdbc.sql("UPDATE assessment_run SET members_frozen_at = ? WHERE id = ?").params(now, runId).update();
    });
  }
}
