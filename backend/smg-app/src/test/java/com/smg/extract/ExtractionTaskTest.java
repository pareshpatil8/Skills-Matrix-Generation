package com.smg.extract;

import static com.smg.extract.ExtractDb.file;
import static com.smg.extract.ExtractDb.mr;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.smg.assessment.TestRuns;
import com.smg.audit.AuditService;
import com.smg.evidence.EvidenceAnalysisTask;
import com.smg.evidence.SonarEvidence;
import com.smg.extract.Extractor.Decision;
import com.smg.extract.Extractor.Outcome;
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** Extraction runs after attribution over attributed MR versions and reports eligibility statistics. */
class ExtractionTaskTest {
  final ExtractDb db = new ExtractDb();
  final DataSourceTransactionManager txm = new DataSourceTransactionManager(db.ds);
  final TaskEngine engine = EngineFixture.engine(db.ds, Clock.systemUTC());
  final JobService jobs = new JobService(db.ds, txm, engine, mock(AuditService.class));
  final Extractor extractor = new Extractor(db.jdbc, new ExtractionProperties(1500, List.of()));
  final SonarEvidence sonar = mock(SonarEvidence.class);
  final ExtractionTask task = new ExtractionTask(db.jdbc, extractor, txm, engine, jobs, Optional.empty(),
      TestRuns.freezer(db.jdbc, txm, java.time.Clock.systemUTC()), sonar);

  @AfterEach
  void close() {
    db.close();
  }

  String run(long runId) {
    TestRuns.create(db.jdbc, runId);
    long taskId = task.submit(runId, Set.of());
    assertThat(task.submit(runId, Set.of())).isEqualTo(taskId);
    Lease lease = engine.claimNext("w1", Duration.ofMinutes(5)).orElseThrow();
    assertThat(lease.fingerprint()).isEqualTo("extract:" + runId);
    task.run(lease);
    return db.jdbc.sql("SELECT state || ' ' || result_json FROM analysis_task WHERE id = ?").param(taskId)
        .query(String.class).single();
  }

  @Test
  void extractsAttributedMergeRequestsOnceWithStats() {
    assertThat(task.taskType()).isEqualTo("EXTRACT");
    db.mr(mr(List.of(file("A.java", "+abcdefg"))));
    db.mr(mr(List.of(file("yarn.lock", "+x"))));
    long late = db.version("MERGE_REQUEST", mr(List.of(file("B.java", "+b"))).toString(), false);
    db.version("COMMIT", "{}", true);
    assertThat(run(7)).isEqualTo("SUCCEEDED {\"changeSets\":2,\"SKIP\":1,\"DETERMINISTIC_ONLY\":0,\"AI_ELIGIBLE\":1,"
        + "\"eligibleFraction\":0.5000,\"estimatedPromptTokens\":2,\"skipReasons\":{\"LOCKFILE\":1}}");
    db.jdbc.sql("INSERT INTO attribution_state (object_version_id, link_count) VALUES (?, 0)").param(late).update();
    assertThat(run(8)).isEqualTo("SUCCEEDED {\"changeSets\":1,\"SKIP\":0,\"DETERMINISTIC_ONLY\":0,\"AI_ELIGIBLE\":1,"
        + "\"eligibleFraction\":1.0000,\"estimatedPromptTokens\":1,\"skipReasons\":{}}");
    assertThat(db.count("SELECT COUNT(*) FROM extraction_result")).isEqualTo(3);
    verify(sonar, times(2)).observe(); // T41: each run derives the deterministic Sonar observations
  }

  /** Collection and attribution are done when extraction starts: a dynamic developer scope is frozen first. */
  @Test
  void extractionFreezesADynamicDeveloperScopeFirst() {
    TestRuns.create(db.jdbc, 9);
    db.jdbc.sql("UPDATE assessment_run SET members_frozen_at = NULL WHERE id = 9").update();
    task.submit(9, Set.of());
    task.run(engine.claimNext("w1", Duration.ofMinutes(5)).orElseThrow());
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM assessment_run WHERE id = 9 AND members_frozen_at IS NOT NULL")
        .query(Long.class).single()).isOne();
  }

  @Test
  void handsOffToEvidenceAnalysisWhenQwenIsConfigured() {
    EvidenceAnalysisTask analysis = mock(EvidenceAnalysisTask.class);
    ExtractionTask withAnalysis = new ExtractionTask(db.jdbc, extractor, txm, engine, jobs, Optional.of(analysis),
        TestRuns.freezer(db.jdbc, txm, java.time.Clock.systemUTC()), sonar);
    long version = db.mr(mr(List.of(file("A.java", "+abcdefg"))));
    withAnalysis.submit(TestRuns.create(db.jdbc, 42), Set.of());
    withAnalysis.run(engine.claimNext("w1", Duration.ofMinutes(5)).orElseThrow());
    verify(analysis).submit(42, extractor.version(), List.of(version));
  }

  @Test
  void statsRoundTheEligibleFractionAndHandleEmptyRuns() {
    ExtractionStats empty = new ExtractionStats();
    assertThat(empty.json()).isEqualTo("{\"changeSets\":0,\"SKIP\":0,\"DETERMINISTIC_ONLY\":0,\"AI_ELIGIBLE\":0,"
        + "\"eligibleFraction\":0,\"estimatedPromptTokens\":0,\"skipReasons\":{}}");
    ExtractionStats s = new ExtractionStats();
    s.add(new Outcome(Decision.AI_ELIGIBLE, List.of(), 10));
    s.add(new Outcome(Decision.AI_ELIGIBLE, List.of(), 5));
    s.add(new Outcome(Decision.SKIP, List.of("DUPLICATE"), 0));
    s.add(new Outcome(Decision.SKIP, List.of("BINARY", "DUPLICATE"), 0));
    s.add(new Outcome(Decision.DETERMINISTIC_ONLY, List.of(), 0));
    s.add(new Outcome(Decision.DETERMINISTIC_ONLY, List.of(), 0));
    assertThat(s.json()).isEqualTo("{\"changeSets\":6,\"SKIP\":2,\"DETERMINISTIC_ONLY\":2,\"AI_ELIGIBLE\":2,"
        + "\"eligibleFraction\":0.3333,\"estimatedPromptTokens\":15,\"skipReasons\":{\"BINARY\":1,\"DUPLICATE\":2}}");
  }
}
