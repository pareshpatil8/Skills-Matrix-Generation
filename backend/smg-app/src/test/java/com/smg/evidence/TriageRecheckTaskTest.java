package com.smg.evidence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.smg.ai.FallbackRouter;
import com.smg.ai.QwenService;
import com.smg.ai.TriageVerdict;
import com.smg.audit.AuditService;
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** TRIAGE_RECHECK: agree, disagree (re-enters as a primary-only ANALYZE), primary down (waits). */
class TriageRecheckTaskTest {
  final EvidenceDb db = new EvidenceDb();
  final TaskEngine engine = EngineFixture.engine(db.ds, Clock.systemUTC());
  final QwenService primary = mock(QwenService.class);
  final FallbackRouter router = mock(FallbackRouter.class);
  final EvidenceAnalysisTask analysis = new EvidenceAnalysisTask(db.jdbc, engine,
      new JobService(db.ds, db.txm, engine, mock(AuditService.class)), primary, Optional.empty(), Optional.empty(),
      db.evidence);
  final TriageRecheckTask task = new TriageRecheckTask(db.jdbc, engine, primary, router, analysis);
  final long flagged = db.analyzeTask("analyze", db.config);

  TriageRecheckTaskTest() {
    when(primary.modelConfigId("evidence-1", "finding-1")).thenReturn(db.config);
    when(primary.modelConfigId("triage-1", "verdict-1")).thenReturn(55L);
  }

  @AfterEach
  void close() {
    db.close();
  }

  Lease lease(Optional<TriageVerdict> primaryVerdict) {
    engine.create("fallback-recheck:" + flagged, "TRIAGE_RECHECK", 0, Set.of());
    Lease lease = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    when(router.recheck(eq(lease), eq(flagged), eq(55L), startsWith("facts {"))).thenReturn(primaryVerdict);
    return lease;
  }

  String state(Lease lease) {
    return db.jdbc.sql("SELECT state || ' ' || COALESCE(result_json, '-') FROM analysis_task WHERE id = ?")
        .param(lease.taskId()).query(String.class).single();
  }

  long reassessTasks() {
    return db.jdbc.sql("SELECT COUNT(*) FROM analysis_task WHERE compatibility_fingerprint LIKE 'reassess:%'")
        .query(Long.class).single();
  }

  @Test
  void typeIsTriageRecheck() {
    assertThat(task.taskType()).isEqualTo("TRIAGE_RECHECK");
  }

  @Test
  void whenThePrimaryAgreesTheItemStaysDropped() {
    Lease lease = lease(Optional.of(TriageVerdict.LOW_VALUE));
    task.run(lease);
    assertThat(state(lease)).isEqualTo("SUCCEEDED {\"primary\":\"LOW_VALUE\",\"reentered\":false}");
    assertThat(reassessTasks()).isZero();
  }

  @Test
  void whenThePrimaryDisagreesThePartReentersAsAPrimaryOnlyAnalyze() {
    Lease lease = lease(Optional.of(TriageVerdict.ANALYSE_WITH_PRIMARY));
    task.run(lease);
    assertThat(state(lease)).isEqualTo("SUCCEEDED {\"primary\":\"ANALYSE_WITH_PRIMARY\",\"reentered\":true}");
    assertThat(db.jdbc.sql("SELECT task_type || ' ' || state || ' ' || compatibility_fingerprint FROM analysis_task "
        + "WHERE compatibility_fingerprint LIKE 'reassess:%'").query(String.class).single())
        .isEqualTo("ANALYZE READY reassess:" + db.result + ":" + db.config + ":1.1.0");
  }

  @Test
  void whenThePrimaryIsDownTheTaskWaitsAndQueuesNothing() {
    Lease lease = lease(Optional.empty());
    task.run(lease);
    assertThat(state(lease)).isEqualTo("RUNNING -");
    assertThat(reassessTasks()).isZero();
  }
}
