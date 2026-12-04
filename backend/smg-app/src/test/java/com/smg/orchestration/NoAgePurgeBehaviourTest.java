package com.smg.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.smg.assessment.RunService;
import com.smg.ingest.gitlab.GitLabDiscovery;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** PR-F043, AT-21: records far older than any window stay after the scheduled jobs run. */
class NoAgePurgeBehaviourTest {
  final TestDb db = new TestDb();

  @AfterEach
  void close() {
    db.close();
  }

  int count(String table) {
    return db.jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
  }

  @Test
  void ancientRecordsSurviveEveryScheduledJob() {
    db.jdbc.sql("INSERT INTO audit_event (occurred_at, category, action, outcome) "
        + "VALUES (TIMESTAMP '2000-01-01 00:00:00+00:00', 'CONFIG', 'OLD', 'SUCCESS')").update();
    TaskEngine engine = db.engine();
    long task = engine.create("old", "EXTRACT", 0, Set.of());
    int audits = count("audit_event");
    int tasks = count("analysis_task");

    db.clock.advance(Duration.ofDays(365 * 20));
    RunService runs = mock(RunService.class);
    when(runs.startScheduled()).thenReturn(0);
    DeltaScheduler scheduler = new DeltaScheduler(db.ds, new DataSourceTransactionManager(db.ds), runs,
        mock(GitLabDiscovery.class), "A", Duration.ofMinutes(15), db.clock);
    scheduler.tick();
    scheduler.discover();
    engine.recoverExpiredLeases();

    assertThat(audits).isPositive();
    assertThat(count("audit_event")).isEqualTo(audits);
    assertThat(count("analysis_task")).isEqualTo(tasks);
    assertThat(db.state(task)).isEqualTo("READY");
  }
}
