package com.smg.scoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;

import com.smg.ai.QwenService;
import com.smg.audit.AuditService;
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

/** SCORE: mapping, contributions, gate and scores with the task's progress event in one transaction. */
class ScoringTaskTest {
  static final OffsetDateTime T1 = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
  static final OffsetDateTime T2 = T1.plusDays(1);

  final ScoringDb db = new ScoringDb();
  final TaskEngine engine = EngineFixture.engine(db.ds, Clock.systemUTC());
  final JobService jobs = new JobService(db.ds, db.txm, engine, mock(AuditService.class));
  final ScoringTask task = new ScoringTask(db.jdbc, db.txm, engine, jobs);

  @AfterEach
  void close() {
    db.close();
  }

  List<String> scores() {
    return db.jdbc.sql("SELECT d.username || ' ' || c.code || ' ' || s.scope_key || ' ' || s.methodology_version_id "
        + "|| ' ' || COALESCE(TO_CHAR(s.proficiency), 'NULL') || ' ' || s.evidence_state FROM competency_score s "
        + "JOIN developer d ON d.id = s.developer_id JOIN competency c ON c.id = s.competency_id "
        + "ORDER BY s.as_of, d.username, c.code, s.scope_key").query(String.class).list();
  }

  /** Ann: parameterized SQL (C/A, D/X) and a unit test (C/B) in two MRs; Bob shares the first observation. */
  void evidence() {
    long s1 = db.source(db.project1);
    long o1 = db.observation(s1, "PARAMETERIZED_SQL", db.ann, 1, "VERIFIED");
    db.attribute(o1, s1, db.bob, 0.8);
    db.observation(db.source(db.project1), "UNIT_TEST_ADDED", db.ann, 1, "VERIFIED");
  }

  @Test
  void runScoresTheScopeAndCompletesWithItsProgressEventInOneTransaction() {
    long m = db.methodology();
    evidence();
    assertThat(task.taskType()).isEqualTo("SCORE");
    task.submit(7, m, "ORG");
    Lease lease = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    assertThat(lease.fingerprint()).isEqualTo("score:7:" + m + ":ORG");
    task.run(lease);
    assertThat(db.jdbc.sql("SELECT state || ' ' || result_json FROM analysis_task WHERE id = ?").param(lease.taskId())
        .query(String.class).single()).isEqualTo("SUCCEEDED {\"scores\":4,\"insufficient\":3}");
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM progress_event WHERE run_id = 7 AND state_json LIKE "
        + "'%SUCCEEDED%'").query(Long.class).single()).isOne();
    assertThat(scores()).containsExactly("ann C ORG " + m + " 3.75 VERIFIED", "ann D ORG " + m + " NULL INSUFFICIENT",
        "bob C ORG " + m + " NULL INSUFFICIENT", "bob D ORG " + m + " NULL INSUFFICIENT");
    assertThat(db.jdbc.sql("SELECT met FROM sufficiency_result ORDER BY developer_id, competency_id")
        .query(Integer.class).list()).containsExactly(1, 0, 0, 0);
    assertThat(db.jdbc.sql("SELECT DISTINCT mapping_rule_version FROM observation_competency_map").query(String.class)
        .list()).containsExactly("map-1");
    assertThat(db.count("observation_competency_map")).isEqualTo(3);
    assertThat(db.jdbc.sql("SELECT TO_CHAR(contribution_value) FROM competency_contribution ORDER BY id").query(String.class).list())
        .containsExactly("1.000", "1.000", ".800", ".800", "1.000");
    assertThat(db.jdbc.sql("SELECT explanation_json FROM competency_score WHERE proficiency IS NOT NULL")
        .query(String.class).single()).contains("\"experimental\":true", "\"dimensions\":");
  }

  @Test
  void reScoringReusesMapsAndContributionsAndAppendsScores() {
    long m = db.methodology();
    evidence();
    Methodology method = Methodology.load(db.jdbc, m);
    assertThat(task.score(method, "ORG", T1)).containsExactly(4, 3);
    assertThat(task.score(method, "ORG", T2)).containsExactly(4, 3);
    assertThat(db.count("observation_competency_map")).isEqualTo(3);
    assertThat(db.count("competency_contribution")).isEqualTo(5);
    assertThat(db.count("competency_score")).isEqualTo(8);
    assertThat(db.count("sufficiency_result")).isEqualTo(8);
  }

  /** DRD §8.2: an import or reference is not a validated claim, and counter-evidence has no rule: neither maps. */
  @Test
  void importsAndUnmappedClaimTypesNeverMap() {
    long m = db.methodology();
    long s = db.source(db.project1);
    db.observation(s, "LIBRARY_IMPORT", db.ann, 1, "VERIFIED");
    db.observation(s, "SQL_STRING_CONCATENATION", db.ann, 1, "VERIFIED");
    assertThat(task.score(Methodology.load(db.jdbc, m), "ORG", T1)).containsExactly(0, 0);
    assertThat(db.count("observation_competency_map")).isZero();
    assertThat(db.count("competency_score")).isZero();
  }

  @Test
  void quarantinedContradictedUnverifiableUnattributedAndSupersededObservationsAreExcluded() {
    long m = db.methodology();
    long s = db.source(db.project1);
    long quarantined = db.observation(s, "PARAMETERIZED_SQL", db.ann, 1, "VERIFIED");
    db.validate(quarantined, "QUARANTINED");
    db.observation(s, "PARAMETERIZED_SQL", db.ann, 1, "CONTRADICTED");
    db.observation(s, "PARAMETERIZED_SQL", db.ann, 1, "UNVERIFIABLE");
    long unattributed = db.insert("INSERT INTO technical_observation (object_version_id, claim_type, facts_json, "
        + "extractor_version, model_config_id, prompt_version, validator_version, input_fingerprint) "
        + "VALUES (?, 'UNIT_TEST_ADDED', '{\"technology\":\"language:java\"}', 'x1', ?, 'p', 'v1', ?)", s, db.config,
        "u".repeat(64));
    db.validate(unattributed, "VERIFIED");
    long old = db.observation(s, "KAFKA_MANUAL_COMMIT", db.ann, 1, "VERIFIED");
    long current = db.insert("INSERT INTO technical_observation (object_version_id, claim_type, facts_json, "
        + "extractor_version, model_config_id, prompt_version, validator_version, input_fingerprint, supersedes_id) "
        + "VALUES (?, 'UNIT_TEST_ADDED', '{\"technology\":\"language:java\"}', 'x1', ?, 'p', 'v2', ?, ?)", s, db.config,
        "c".repeat(64), old);
    db.attribute(current, s, db.ann, 1);
    db.validate(current, "QUARANTINED");
    db.validate(current, "PARTIALLY_SUPPORTED");
    task.score(Methodology.load(db.jdbc, m), "ORG", T1);
    assertThat(db.jdbc.sql("SELECT DISTINCT observation_id FROM observation_competency_map").query(Long.class).list())
        .containsExactly(current);
  }

  /** Invariant 17: a methodology-only change re-scores from stored observations; Qwen is never called. */
  @Test
  void aMethodologyChangeReScoresWithZeroQwenCalls() {
    QwenService qwen = mock(QwenService.class, i -> {
      throw new AssertionError("Qwen must not be called");
    });
    long m1 = db.methodology();
    long m2 = db.methodology("m2", ScoringDb.params(ScoringDb.RULES, ScoringDb.GATE, "{\"BREADTH\":1}"));
    evidence();
    task.score(Methodology.load(db.jdbc, m1), "ORG", T1);
    task.score(Methodology.load(db.jdbc, m2), "ORG", T2);
    verifyNoInteractions(qwen);
    assertThat(db.count("task_attempt")).isZero();
    assertThat(db.count("observation_competency_map")).isEqualTo(3);
    assertThat(scores()).contains("ann C ORG " + m1 + " 3.75 VERIFIED", "ann C ORG " + m2 + " 10.00 VERIFIED");
  }

  /** Invariant 10: each scope_key gets its own score. */
  @Test
  void differentScopesGiveSeparateScores() {
    long m = db.methodology();
    evidence();
    db.observation(db.source(db.project2), "KAFKA_MANUAL_COMMIT", db.ann, 1, "VERIFIED");
    Methodology method = Methodology.load(db.jdbc, m);
    task.score(method, "ORG", T1);
    task.score(method, "PROJECT:" + db.project2, T1);
    assertThat(scores()).filteredOn(s -> s.startsWith("ann C")).containsExactly("ann C ORG " + m + " 5.00 VERIFIED",
        "ann C PROJECT:" + db.project2 + " " + m + " 2.50 VERIFIED");
  }

  @Test
  void aFailureBeforeCommitLeavesNoScoringRows() {
    TaskEngine failing = spy(engine);
    doThrow(new IllegalStateException("boom")).when(failing).complete(any(), anyString());
    ScoringTask t = new ScoringTask(db.jdbc, db.txm, failing, jobs);
    long m = db.methodology();
    evidence();
    t.submit(7, m, "ORG");
    Lease lease = failing.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    assertThatThrownBy(() -> t.run(lease)).hasMessage("boom");
    for (String table : List.of("observation_competency_map", "competency_contribution", "sufficiency_result",
        "competency_score")) {
      assertThat(db.count(table)).as(table).isZero();
    }
  }

  @Test
  void aRuleNamingAnUnknownIndicatorFails() {
    long m = db.methodology("bad", ScoringDb.params(ScoringDb.RULES.replace("C/B", "C/Z"), ScoringDb.GATE,
        ScoringDb.WEIGHTS));
    evidence();
    assertThatThrownBy(() -> task.score(Methodology.load(db.jdbc, m), "ORG", T1))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("C/Z");
  }

  @Test
  void onlyOrgOrAProjectScopeIsAccepted() {
    for (String bad : List.of("", "org", "PROJECT:", "PROJECT:0", "PROJECT:x", "ORG:1", "PROJECT:1 ")) {
      assertThatThrownBy(() -> task.submit(7, 1, bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
    }
    task.submit(7, 1, "PROJECT:12");
    assertThat(db.jdbc.sql("SELECT compatibility_fingerprint FROM analysis_task").query(String.class).single())
        .isEqualTo("score:7:1:PROJECT:12");
  }

  @Test
  void atMostOneMethodologyIsActiveAndInsufficientNeverHasAProficiency() {
    String active = "INSERT INTO methodology_version (name, taxonomy_version_id, mapping_rule_version, params_json, "
        + "status, active_slot, activated_at) VALUES (?, ?, 'r', '{}', 'ACTIVE', 1, CURRENT_TIMESTAMP)";
    db.jdbc.sql(active).params("a1", db.taxonomy).update();
    assertThatThrownBy(() -> db.jdbc.sql(active).params("a2", db.taxonomy).update())
        .isInstanceOf(DataIntegrityViolationException.class);
    long m = db.methodology();
    assertThatThrownBy(() -> db.jdbc.sql("INSERT INTO competency_score (developer_id, competency_id, scope_key, "
        + "methodology_version_id, as_of, proficiency, evidence_state, explanation_json) "
        + "VALUES (?, ?, 'ORG', ?, CURRENT_TIMESTAMP, 0, 'INSUFFICIENT', '{}')").params(db.ann, db.competencyC, m)
        .update()).isInstanceOf(DataIntegrityViolationException.class);
  }
}
