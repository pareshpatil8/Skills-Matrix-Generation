package com.smg.scoring;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.DENIED;
import static com.smg.audit.AuditService.Outcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.smg.assessment.RunService;
import com.smg.assessment.TestRuns;
import com.smg.audit.AuditService;
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** PR-F041/F042: DRAFT -> PENDING -> ACTIVE with a four-eyes approval, one ACTIVE, audit, re-score without Qwen. */
class MethodologyServiceTest {
  final ScoringDb db = new ScoringDb();
  final TaskEngine engine = EngineFixture.engine(db.ds, Clock.systemUTC());
  final AuditService audit = mock(AuditService.class);
  final JobService jobs = new JobService(db.ds, db.txm, engine, mock(AuditService.class));
  final ScoringTask scoring = new ScoringTask(db.jdbc, db.txm, engine, jobs, mock(com.smg.publication.Publication.class), ScoringTaskTest.CLOCK);
  final RunService runs = TestRuns.rescoreOnly(db.jdbc, db.txm, audit, scoring, ScoringTaskTest.CLOCK);
  final MethodologyService service = new MethodologyService(db.jdbc, db.txm, audit, scoring, runs,
      ScoringTaskTest.CLOCK);
  final long author = db.user("author");
  final long approver = db.user("approver");

  @AfterEach
  void close() {
    db.close();
  }

  String status(long id) {
    return db.jdbc.sql("SELECT status FROM methodology_version WHERE id = ?").param(id).query(String.class).single();
  }

  static void assertStatus(Runnable call, HttpStatus status) {
    assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class,
        e -> assertThat(e.getStatusCode()).isEqualTo(status));
  }

  @Test
  void aDraftCopiesItsSourceAndIsAudited() {
    long source = db.methodology();
    db.jdbc.sql("UPDATE methodology_version SET status = 'RETIRED' WHERE id = ?").param(source).update();
    long copy = service.draft(source, "m2", "author");
    assertThat(copy).isNotEqualTo(source);
    assertThat(db.jdbc.sql("SELECT name || '|' || status || '|' || taxonomy_version_id || '|' || mapping_rule_version "
        + "|| '|' || params_json FROM methodology_version WHERE id = ?").param(copy).query(String.class).single())
        .isEqualTo("m2|DRAFT|" + db.taxonomy + "|map-1|" + MethodologyTest.BASE);
    verify(audit).record(CONFIG, "METHODOLOGY_DRAFTED", SUCCESS, "author", "METHODOLOGY", String.valueOf(copy),
        "m2 from " + source);
    assertStatus(() -> service.draft(source, "m2", "author"), HttpStatus.CONFLICT);
    assertStatus(() -> service.draft(999_999, "m3", "author"), HttpStatus.NOT_FOUND);
    assertThat(db.count("methodology_version")).isEqualTo(3); // V18 seed, source, copy
    assertThat(LevelDescriptors.load(db.jdbc, copy)).hasSize(11).isEqualTo(LevelDescriptors.load(db.jdbc, source));
  }

  /** PR-F057: a DRAFT's level descriptors are replaced only by a complete set, audited; other states are immutable. */
  @Test
  void onlyADraftsLevelDescriptorsCanBeReplacedAndOnlyByACompleteSet() {
    long m = db.methodology();
    var levels = LevelDescriptorsTest.concat(LevelDescriptorsTest.set("*"), LevelDescriptorsTest.set("JAVA"));
    service.editLevels(m, levels, "author");
    assertThat(LevelDescriptors.load(db.jdbc, m)).isEqualTo(levels);
    verify(audit).record(CONFIG, "METHODOLOGY_LEVELS_EDITED", SUCCESS, "author", "METHODOLOGY", String.valueOf(m),
        "m1");
    assertReason(() -> service.editLevels(m, LevelDescriptorsTest.set("KAFKA"), "author"),
        "Level descriptors need the generic set *; Unknown technology KAFKA");
    service.submit(m, "author");
    assertStatus(() -> service.editLevels(m, levels, "author"), HttpStatus.CONFLICT);
    assertStatus(() -> service.editLevels(999_999, levels, "author"), HttpStatus.NOT_FOUND);
    assertThat(LevelDescriptors.load(db.jdbc, m)).isEqualTo(levels);
  }

  @Test
  void aDraftWithoutCompleteLevelDescriptorsCannotBeSubmitted() {
    long m = db.methodology();
    db.jdbc.sql("DELETE FROM level_descriptor WHERE methodology_version_id = ? AND score_level = 10").param(m).update();
    assertReason(() -> service.submit(m, "author"), "Level descriptors for * must cover levels 0-10 once each");
    assertThat(status(m)).isEqualTo("DRAFT");
  }

  @Test
  void onlyADraftsParamsCanBeEditedAndOnlyWithValidParams() {
    long m = db.methodology();
    String edited = MethodologyTest.BASE.replace("\"decay\":0.5", "\"decay\":0.25");
    service.edit(m, edited, "author");
    assertThat(db.jdbc.sql("SELECT params_json FROM methodology_version WHERE id = ?").param(m).query(String.class)
        .single()).isEqualTo(edited);
    verify(audit).record(CONFIG, "METHODOLOGY_EDITED", SUCCESS, "author", "METHODOLOGY", String.valueOf(m), "m1");
    assertReason(() -> service.edit(m, "{}", "author"), "Methodology params are invalid");
    assertReason(() -> service.edit(m, MethodologyTest.BASE.replace("\"decay\":0.5", "\"decay\":1"), "author"),
        "invalid methodology params");
    service.submit(m, "author");
    assertStatus(() -> service.edit(m, edited, "author"), HttpStatus.CONFLICT);
    assertStatus(() -> service.edit(999_999, edited, "author"), HttpStatus.NOT_FOUND);
    assertThat(db.jdbc.sql("SELECT params_json FROM methodology_version WHERE id = ?").param(m).query(String.class)
        .single()).isEqualTo(edited);
  }

  @Test
  void submitMovesADraftToPendingAndRecordsTheSubmitter() {
    long m = db.methodology();
    service.submit(m, "author");
    assertThat(status(m)).isEqualTo("PENDING");
    assertThat(db.jdbc.sql("SELECT submitted_by FROM methodology_version WHERE id = ?").param(m).query(Long.class)
        .single()).isEqualTo(author);
    verify(audit).record(CONFIG, "METHODOLOGY_SUBMITTED", SUCCESS, "author", "METHODOLOGY", String.valueOf(m), "m1");
    assertStatus(() -> service.submit(m, "author"), HttpStatus.CONFLICT);
    assertStatus(() -> service.submit(999_999, "author"), HttpStatus.NOT_FOUND);
  }

  @Test
  void aDraftWithInvalidParamsCannotBeSubmitted() {
    long m = db.methodology("bad", "{}");
    assertReason(() -> service.submit(m, "author"), "Methodology params are invalid");
    assertThat(status(m)).isEqualTo("DRAFT");
  }

  static void assertReason(Runnable call, String reason) {
    assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class, e -> {
      assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
      assertThat(e.getReason()).isEqualTo(reason);
    });
  }

  /** R5 #7: rule indicators must exist in the bound taxonomy, and gate values must be within bounds. */
  @Test
  void submitRejectsUnknownIndicatorsAndOutOfBoundsGatesWithReasons() {
    long unknown = db.methodology("unknown", ScoringDb.params(ScoringDb.RULES.replace("\"C/B\"", "\"C/Z\",\"Q/A\",\"C/Z\""),
        ScoringDb.GATE, ScoringDb.WEIGHTS));
    assertReason(() -> service.submit(unknown, "author"), "Unknown indicator C/Z; Unknown indicator Q/A");
    long gate = db.methodology("gate", ScoringDb.params(ScoringDb.RULES,
        ScoringDb.GATE.replace("\"minSources\":2", "\"minSources\":0"), ScoringDb.WEIGHTS));
    assertReason(() -> service.submit(gate, "author"), "invalid sufficiency gate");
    assertThat(List.of(status(unknown), status(gate))).containsExactly("DRAFT", "DRAFT");
  }

  /** R5 #2: a DRAFT taxonomy is still editable, so a methodology bound to it cannot be submitted. */
  @Test
  void submitNeedsAnActiveOrRetiredTaxonomy() {
    long m = db.methodology();
    db.jdbc.sql("UPDATE taxonomy_version SET status = 'DRAFT', approved_by = NULL, activated_at = NULL WHERE id = ?")
        .param(db.taxonomy).update();
    assertStatus(() -> service.submit(m, "author"), HttpStatus.CONFLICT);
    db.jdbc.sql("UPDATE taxonomy_version SET status = 'ACTIVE', active_slot = 1, approved_by = ?, "
        + "activated_at = CURRENT_TIMESTAMP WHERE id = ?").params(approver, db.taxonomy).update();
    service.submit(m, "author");
    assertThat(status(m)).isEqualTo("PENDING");
  }

  @Test
  void onlyAPendingVersionCanBeApproved() {
    long m = db.methodology();
    assertStatus(() -> service.approve(m, "approver", "sample-1"), HttpStatus.CONFLICT);
    assertStatus(() -> service.approve(999_999, "approver", "sample-1"), HttpStatus.NOT_FOUND);
    service.submit(m, "author");
    service.approve(m, "approver", "sample-1");
    assertStatus(() -> service.approve(m, "approver", "sample-1"), HttpStatus.CONFLICT);
    verify(audit, never()).record(eq(CONFIG), anyString(), eq(DENIED), any(), any(), any(), any());
  }

  @Test
  void theSubmitterCannotApproveTheirOwnVersion() {
    long m = db.methodology();
    service.submit(m, "author");
    assertStatus(() -> service.approve(m, "author", "sample-1"), HttpStatus.FORBIDDEN);
    assertThat(status(m)).isEqualTo("PENDING");
    assertThat(db.count("method_approval")).isZero();
    verify(audit).record(CONFIG, "METHODOLOGY_APPROVED", DENIED, "author", "METHODOLOGY", String.valueOf(m),
        "The submitter cannot decide on their own methodology");
    assertStatus(() -> service.reject(m, "author", "no"), HttpStatus.FORBIDDEN);
    verify(audit).record(CONFIG, "METHODOLOGY_REJECTED", DENIED, "author", "METHODOLOGY", String.valueOf(m),
        "The submitter cannot decide on their own methodology");
    assertThat(status(m)).isEqualTo("PENDING");
    assertThat(db.count("method_approval")).isZero();
  }

  @Test
  void rejectionReturnsTheVersionToDraftWithARecordedRationale() {
    long m = db.methodology();
    assertStatus(() -> service.reject(m, "approver", "why"), HttpStatus.CONFLICT);
    service.submit(m, "author");
    service.reject(m, "approver", "weights not calibrated");
    assertThat(status(m)).isEqualTo("DRAFT");
    assertThat(db.jdbc.sql("SELECT approver || ' ' || decision || ' ' || rationale || ' ' || TO_CHAR(decided_at, "
        + "'YYYY-MM-DD') FROM method_approval").query(String.class).single())
        .isEqualTo(approver + " REJECTED weights not calibrated 2026-01-01");
    verify(audit).record(CONFIG, "METHODOLOGY_REJECTED", SUCCESS, "approver", "METHODOLOGY", String.valueOf(m),
        "weights not calibrated");
    service.submit(m, "author");
    assertThat(status(m)).isEqualTo("PENDING");
    assertThatThrownBy(() -> db.jdbc.sql("INSERT INTO method_approval (methodology_version_id, approver, decision, "
        + "decided_at) VALUES (?, ?, 'REJECTED', CURRENT_TIMESTAMP)").params(m, approver).update())
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> db.jdbc.sql("INSERT INTO method_approval (methodology_version_id, approver, decision, "
        + "decided_at) VALUES (?, ?, 'APPROVED', CURRENT_TIMESTAMP)").params(m, approver).update())
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  /** The re-score enqueue is part of the activation: if it fails, nothing of the activation remains. */
  @Test
  void aFailingReScoreEnqueueRollsBackTheActivation() {
    ScoringTask failing = spy(scoring);
    doThrow(new IllegalStateException("enqueue failed")).when(failing).enqueue(anyLong(), anyLong());
    MethodologyService atomic = new MethodologyService(db.jdbc, db.txm, audit, failing, runs, ScoringTaskTest.CLOCK);
    long m1 = db.methodology();
    long m2 = db.methodology("m2", ScoringDb.params(ScoringDb.RULES, ScoringDb.GATE, ScoringDb.WEIGHTS));
    atomic.submit(m1, "author");
    atomic.approve(m1, "approver", "sample-1");
    db.observation(db.source(db.project1), "PARAMETERIZED_SQL", db.ann, 1, "VERIFIED");
    scoring.score(Methodology.load(db.jdbc, m1), TestRuns.scoped(db.jdbc, 7), ScoringTaskTest.T1);
    db.jdbc.sql("UPDATE assessment_run SET publication_state = 'FINALIZED' WHERE id = 7").update();
    atomic.submit(m2, "author");
    assertThatThrownBy(() -> atomic.approve(m2, "approver", "sample-1")).hasMessage("enqueue failed");
    assertThat(List.of(status(m1), status(m2))).containsExactly("ACTIVE", "PENDING");
    assertThat(db.count("method_approval")).isOne();
    assertThat(db.count("analysis_task")).isZero();
    assertThat(db.count("assessment_run")).isOne(); // the RESCORE run rolled back too
  }

  @Test
  void approvalActivatesProspectivelyRetiresThePreviousActiveAndIsRecorded() {
    long m1 = db.methodology();
    long m2 = db.methodology("m2", ScoringDb.params(ScoringDb.RULES, ScoringDb.GATE, ScoringDb.WEIGHTS));
    service.submit(m1, "author");
    assertThat(service.approve(m1, "approver", "sample-1")).isZero();
    service.submit(m2, "approver");
    service.approve(m2, "author", "sample-1");
    assertThat(status(m1)).isEqualTo("RETIRED");
    assertThat(status(m2)).isEqualTo("ACTIVE");
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM methodology_version WHERE status = 'ACTIVE'").query(Long.class)
        .single()).isOne();
    assertThat(db.jdbc.sql("SELECT activated_at FROM methodology_version WHERE id = ?").param(m2)
        .query(OffsetDateTime.class).single()).isEqualTo(ScoringTaskTest.T1);
    assertThat(db.jdbc.sql("SELECT methodology_version_id || ' ' || approver || ' ' || decision || ' ' "
        + "|| sample_review_ref FROM method_approval ORDER BY id").query(String.class).list())
        .containsExactly(m1 + " " + approver + " APPROVED sample-1", m2 + " " + author + " APPROVED sample-1");
    verify(audit).record(CONFIG, "METHODOLOGY_APPROVED", SUCCESS, "author", "METHODOLOGY", String.valueOf(m2),
        "sample-1");
    verify(audit).record(CONFIG, "METHODOLOGY_ACTIVATED", SUCCESS, "author", "METHODOLOGY", String.valueOf(m2), "m2");
  }

  /**
   * PR-F042, invariant 17: activation opens one RESCORE run per scored scope, a copy of that scope's latest published
   * run with frozen members (R6 #7), and
   * re-scores from stored observations; Qwen cannot be called (ScoringIsolationTest).
   */
  @Test
  void activationOpensAReScoreRunPerScoredScopeWithZeroQwenCalls() {
    long m1 = db.methodology();
    long m2 = db.methodology("m2", ScoringDb.params(ScoringDb.RULES, ScoringDb.GATE, "{\"BREADTH\":1}"));
    db.observation(db.source(db.project1), "PARAMETERIZED_SQL", db.ann, 1, "VERIFIED");
    Methodology method1 = Methodology.load(db.jdbc, m1);
    scoring.score(method1, TestRuns.scoped(db.jdbc, 7), ScoringTaskTest.T1);
    db.jdbc.sql("UPDATE assessment_run SET window_from = ? WHERE id = 7").param(ScoringDb.EVENT_TIME.minusDays(1))
        .update();
    // same scope as 7, later, never a source: 9 published without frozen members, 11 frozen but unpublished
    TestRuns.scoped(db.jdbc, 9);
    db.jdbc.sql("DELETE FROM run_scope_developer WHERE run_id = 9").update();
    db.jdbc.sql("UPDATE assessment_run SET members_frozen_at = NULL, publication_state = 'FINALIZED' WHERE id = 9")
        .update();
    TestRuns.scoped(db.jdbc, 11);
    db.jdbc.sql("UPDATE assessment_run SET scope_key = 'test-7' WHERE id IN (9, 11)").update();
    long project1Only = TestRuns.scoped(db.jdbc, 8);
    db.jdbc.sql("DELETE FROM run_scope_project WHERE run_id = 8 AND project_id <> ?").param(db.project1).update();
    db.jdbc.sql("DELETE FROM run_scope_developer WHERE run_id = 8 AND developer_id <> ?").param(db.ann).update();
    scoring.score(method1, project1Only, ScoringTaskTest.T1);
    db.jdbc.sql("UPDATE assessment_run SET publication_state = 'PARTIALLY_PUBLISHED' WHERE id IN (7, 8)").update();
    TestRuns.scoped(db.jdbc, 10); // never scored: no re-score
    long observations = db.count("technical_observation");
    service.submit(m2, "author");
    assertThat(service.approve(m2, "approver", "sample-1")).isEqualTo(2);
    assertThat(db.jdbc.sql("SELECT scope_key || ' ' || run_type || ' ' || methodology_version_id || ' ' "
        + "|| COALESCE(TO_CHAR(window_from, 'YYYY-MM-DD'), '-') || ' ' || (SELECT COUNT(*) FROM run_scope_developer d "
        + "WHERE d.run_id = r.id) || ' ' || (SELECT COUNT(*) FROM run_scope_project p WHERE p.run_id = r.id) "
        + "FROM assessment_run r WHERE run_type = 'RESCORE' ORDER BY scope_key").query(String.class).list())
        .containsExactly("test-7 RESCORE " + m2 + " 2025-11-30 2 2", "test-8 RESCORE " + m2 + " - 1 1");
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM analysis_task t JOIN task_subscriber s ON s.task_id = t.id "
        + "JOIN assessment_run r ON r.id = s.run_id WHERE r.run_type = 'RESCORE' AND t.compatibility_fingerprint = "
        + "'score:' || r.id || ':' || ?").param(m2).query(Long.class).single()).isEqualTo(2);
    for (Lease lease; (lease = engine.claimNext("w", Duration.ofMinutes(5)).orElse(null)) != null; ) {
      scoring.run(lease);
    }
    assertThat(db.count("technical_observation")).isEqualTo(observations);
    assertThat(db.jdbc.sql("SELECT DISTINCT scope_key FROM competency_score WHERE methodology_version_id = ? "
        + "ORDER BY 1").param(m2).query(String.class).list()).containsExactly("test-7", "test-8");
    assertThat(List.of(status(m1), status(m2))).containsExactly("DRAFT", "ACTIVE");
  }
}
