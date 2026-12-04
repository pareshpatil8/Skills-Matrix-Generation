package com.smg.evidence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.smg.ai.QwenService;
import com.smg.ai.QwenService.ChatResult;
import com.smg.audit.AuditService;
import com.smg.evidence.Validator.Accept;
import com.smg.evidence.Validator.Versions;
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
import tools.jackson.databind.node.ObjectNode;

/** FAT-08: selective reassessment of fallback observations; supersession keeps both rows and both provenances. */
class ReassessmentTest {
  final EvidenceDb db = new EvidenceDb();
  final TaskEngine engine = EngineFixture.engine(db.ds, Clock.systemUTC());
  final QwenService primary = mock(QwenService.class);
  final EvidenceAnalysisTask analysis = new EvidenceAnalysisTask(db.jdbc, engine,
      new JobService(db.ds, db.txm, engine, mock(AuditService.class)), primary, Optional.empty(), Optional.empty(),
      db.evidence);
  final long cpu = db.fallbackConfig();

  ReassessmentTest() {
    when(primary.available()).thenReturn(true);
    when(primary.modelConfigId("evidence-1", "finding-1")).thenReturn(db.config);
    when(primary.inputBudgetTokens()).thenReturn(235_000 - 2048 - 11_750);
  }

  @AfterEach
  void close() {
    db.close();
  }

  Reassessment rule(double below, int lines, String... types) {
    return new Reassessment(db.jdbc, primary, analysis, new ReassessProperties(below, lines, Set.of(types)));
  }

  /** An accepted observation of the part under {@code modelConfig}; a FALLBACK attempt exists for the CPU config. */
  long observe(long modelConfig, ObjectNode finding) {
    Part part = db.part();
    Versions v = new Versions(modelConfig, "evidence-1", "1.1.0");
    return db.evidence.accept(part, (Accept) new Validator(db.jdbc, db.evidence).validate(finding, part, v), v);
  }

  long fallbackObservation(ObjectNode finding) {
    db.attempt(db.jdbc.sql("SELECT MIN(id) FROM analysis_task").query(Long.class).single(), cpu, "FALLBACK");
    return observe(cpu, finding);
  }

  long reassessTasks() {
    return db.jdbc.sql("SELECT COUNT(*) FROM analysis_task WHERE compatibility_fingerprint LIKE 'reassess:%'")
        .query(Long.class).single();
  }

  @Test
  void nothingIsQueuedWhileThePrimaryIsDown() {
    fallbackObservation(db.finding().put("confidence", 0.1));
    when(primary.available()).thenReturn(false);
    assertThat(rule(0.7, 40).enqueue()).isZero();
    assertThat(reassessTasks()).isZero();
  }

  @Test
  void anObservationThatIsNotUncertainComplexOrHighImpactIsNotRerun() {
    fallbackObservation(db.finding()); // confidence 0.8, 2 lines, PARAMETERIZED_SQL
    assertThat(rule(0.8, 3, "UNIT_TEST_ADDED").enqueue()).isZero(); // exactly at the confidence threshold
    assertThat(reassessTasks()).isZero();
  }

  @Test
  void anUncertainObservationIsQueuedOnce() {
    fallbackObservation(db.finding().put("confidence", 0.5));
    assertThat(rule(0.7, 40).enqueue()).isOne();
    assertThat(rule(0.7, 40).enqueue()).as("already queued").isZero();
    assertThat(reassessTasks()).isOne();
  }

  @Test
  void aComplexObservationIsQueued() {
    fallbackObservation(db.finding()); // a 2-line span
    assertThat(rule(0.1, 3).enqueue()).isZero();
    assertThat(rule(0.1, 2).enqueue()).isOne();
  }

  @Test
  void aHighImpactClaimTypeIsQueued() {
    fallbackObservation(db.finding());
    assertThat(rule(0.1, 99, "UNIT_TEST_ADDED").enqueue()).isZero();
    assertThat(rule(0.1, 99, "PARAMETERIZED_SQL").enqueue()).isOne();
  }

  @Test
  void anObservationWithoutAConfidenceCountsAsUncertain() {
    long id = fallbackObservation(db.finding());
    db.jdbc.sql("UPDATE technical_observation SET facts_json = '{}' WHERE id = ?").param(id).update();
    assertThat(rule(0.1, 99).enqueue()).isOne();
  }

  @Test
  void aPrimaryObservationIsNeverReassessed() {
    observe(db.config, db.finding().put("confidence", 0.1));
    assertThat(rule(0.7, 1, "PARAMETERIZED_SQL").enqueue()).isZero();
  }

  @Test
  void theReassessmentSupersedesTheFallbackObservationAndKeepsBothRowsAndProvenance() {
    long fromFallback = fallbackObservation(db.finding().put("confidence", 0.5));
    assertThat(rule(0.7, 40).enqueue()).isOne();
    Lease lease = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    assertThat(lease.fingerprint()).isEqualTo("reassess:" + db.result + ":" + db.config + ":1.1.0");
    when(primary.chat(anyLong(), eq(db.config), anyList())).thenAnswer(i -> {
      db.attempt(i.getArgument(0), db.config);
      return new ChatResult(EvidenceAnalysisTaskTest.findings(db.finding()), "qwen", 1, 1);
    });
    analysis.run(lease);

    assertThat(db.jdbc.sql("SELECT id || ':' || model_config_id || ':' || COALESCE(TO_CHAR(supersedes_id), '-') "
        + "FROM technical_observation ORDER BY id").query(String.class).list())
        .hasSize(2).first().isEqualTo(fromFallback + ":" + cpu + ":-");
    long fromPrimary = db.jdbc.sql("SELECT id FROM technical_observation WHERE supersedes_id = ?")
        .param(fromFallback).query(Long.class).single();
    assertThat(db.jdbc.sql("SELECT model_config_id FROM technical_observation WHERE id = ?").param(fromPrimary)
        .query(Long.class).single()).isEqualTo(db.config);
    assertThat(db.evidence.accepted(db.developer)).containsExactly(fromPrimary);
    assertThat(db.jdbc.sql("SELECT facts_json FROM technical_observation WHERE id = ?").param(fromFallback)
        .query(String.class).single()).contains("\"confidence\":0.5"); // never updated in place
    assertThat(rule(0.7, 40).enqueue()).as("the superseded row is no longer a candidate").isZero();
    assertThat(List.of(cpu, db.config)).doesNotHaveDuplicates();
  }
}
