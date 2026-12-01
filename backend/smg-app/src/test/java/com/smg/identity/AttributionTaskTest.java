package com.smg.identity;

import static com.smg.identity.IdentityDb.commit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.smg.assessment.TestRuns;
import com.smg.audit.AuditService;
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** The attribution task attributes every new version once, after collection. */
class AttributionTaskTest {
  final IdentityDb db = new IdentityDb();
  final DataSourceTransactionManager txm = new DataSourceTransactionManager(db.ds);
  final TaskEngine engine = EngineFixture.engine(db.ds, Clock.systemUTC());
  final JobService jobs = new JobService(db.ds, txm, engine, mock(AuditService.class));
  final AttributionTask task = new AttributionTask(db.jdbc, db.attribution, txm, engine, jobs);

  @AfterEach
  void close() {
    db.close();
  }

  @Test
  void attributesAllNewVersionsOnceAndCompletes() {
    long project = db.project(db.gitlab, "g/a");
    long done = db.version(project, "COMMIT", commit("A", "a@x.io", "a@x.io", "x").toString());
    db.attribution.attribute(done);
    db.version(project, "COMMIT", commit("A", "a@x.io", "c@x.io", "x").toString());
    db.version(project, "COMMIT", commit("B", "b@x.io", "b@x.io", "x").toString());
    assertThat(task.taskType()).isEqualTo("IDENTITY_ATTRIBUTE");
    TestRuns.create(db.jdbc, 7);
    long taskId = task.submit(7, Set.of());
    assertThat(task.submit(7, Set.of())).isEqualTo(taskId);
    Lease lease = engine.claimNext("w1", Duration.ofMinutes(5)).orElseThrow();
    assertThat(lease.fingerprint()).isEqualTo("identity:7");
    task.run(lease);
    assertThat(db.jdbc.sql("SELECT state || ' ' || result_json FROM analysis_task WHERE id = ?").param(taskId)
        .query(String.class).single()).isEqualTo("SUCCEEDED {\"links\":3}");
    assertThat(db.count("SELECT COUNT(*) FROM attribution_state")).isEqualTo(3);
    assertThat(db.count("SELECT COUNT(*) FROM contribution_link")).isEqualTo(4);
  }
}
