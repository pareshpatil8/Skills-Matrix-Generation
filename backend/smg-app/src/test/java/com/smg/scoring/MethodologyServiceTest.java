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
  final ScoringTask scoring = new ScoringTask(db.jdbc, db.txm, engine, jobs, ScoringTaskTest.CLOCK);
  final MethodologyService service = new MethodologyService(db.jdbc, db.txm, audit, scoring, ScoringTaskTest.CLOCK);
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
    assertStatus(() -> service.submit(m, "author"), HttpStatus.CONFLICT);
    assertThat(status(m)).isEqualTo("DRAFT");
  }

  @Test
  void onlyAPendingVersionCanBeApproved() {
    long m = db.methodology();
    assertStatus(() -> service.approve(m, "approver"), HttpStatus.CONFLICT);
    assertStatus(() -> service.approve(999_999, "approver"), HttpStatus.NOT_FOUND);
    service.submit(m, "author");
    service.approve(m, "approver");
    assertStatus(() -> service.approve(m, "approver"), HttpStatus.CONFLICT);
    verify(audit, never()).record(eq(CONFIG), anyString(), eq(DENIED), any(), any(), any(), any());
  }

  @Test
  void theSubmitterCannotApproveTheirOwnVersion() {
    long m = db.methodology();
    service.submit(m, "author");
    assertStatus(() -> service.approve(m, "author"), HttpStatus.FORBIDDEN);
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
  }

  /** The re-score enqueue is part of the activation: if it fails, nothing of the activation remains. */
  @Test
  void aFailingReScoreEnqueueRollsBackTheActivation() {
    ScoringTask failing = spy(scoring);
    doThrow(new IllegalStateException("enqueue failed")).when(failing).enqueue(anyLong(), anyLong(), anyString());
    MethodologyService atomic = new MethodologyService(db.jdbc, db.txm, audit, failing, ScoringTaskTest.CLOCK);
    long m1 = db.methodology();
    long m2 = db.methodology("m2", ScoringDb.params(ScoringDb.RULES, ScoringDb.GATE, ScoringDb.WEIGHTS));
    atomic.submit(m1, "author");
    atomic.approve(m1, "approver");
    scoring.submit(7, m1, "ORG");
    atomic.submit(m2, "author");
    assertThatThrownBy(() -> atomic.approve(m2, "approver")).hasMessage("enqueue failed");
    assertThat(List.of(status(m1), status(m2))).containsExactly("ACTIVE", "PENDING");
    assertThat(db.count("method_approval")).isOne();
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM analysis_task WHERE compatibility_fingerprint LIKE ?")
        .param("%:" + m2 + ":%").query(Long.class).single()).isZero();
  }

  @Test
  void approvalActivatesProspectivelyRetiresThePreviousActiveAndIsRecorded() {
    long m1 = db.methodology();
    long m2 = db.methodology("m2", ScoringDb.params(ScoringDb.RULES, ScoringDb.GATE, ScoringDb.WEIGHTS));
    service.submit(m1, "author");
    assertThat(service.approve(m1, "approver")).isZero();
    service.submit(m2, "approver");
    service.approve(m2, "author");
    assertThat(status(m1)).isEqualTo("RETIRED");
    assertThat(status(m2)).isEqualTo("ACTIVE");
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM methodology_version WHERE status = 'ACTIVE'").query(Long.class)
        .single()).isOne();
    assertThat(db.jdbc.sql("SELECT activated_at FROM methodology_version WHERE id = ?").param(m2)
        .query(OffsetDateTime.class).single()).isEqualTo(ScoringTaskTest.T1);
    assertThat(db.jdbc.sql("SELECT methodology_version_id || ' ' || approver || ' ' || decision FROM method_approval "
        + "ORDER BY id").query(String.class).list())
        .containsExactly(m1 + " " + approver + " APPROVED", m2 + " " + author + " APPROVED");
    verify(audit).record(CONFIG, "METHODOLOGY_ACTIVATED", SUCCESS, "author", "METHODOLOGY", String.valueOf(m2), "m2");
  }

  /** PR-F042, invariant 17: activation re-scores each scored scope from stored observations; Qwen is never called. */
  @Test
  void activationEnqueuesReScoringOfEachScopeOnItsLatestRunWithZeroQwenCalls() {
    QwenService qwen = mock(QwenService.class, i -> {
      throw new AssertionError("Qwen must not be called");
    });
    long m1 = db.methodology();
    long m2 = db.methodology("m2", ScoringDb.params(ScoringDb.RULES, ScoringDb.GATE, "{\"BREADTH\":1}"));
    db.observation(db.source(db.project1), "PARAMETERIZED_SQL", db.ann, 1, "VERIFIED");
    scoring.submit(9, m1, "ORG");
    scoring.submit(7, m1, "ORG");
    scoring.submit(8, m1, "PROJECT:" + db.project1);
    long observations = db.count("technical_observation");
    service.submit(m2, "author");
    assertThat(service.approve(m2, "approver")).isEqualTo(2);
    assertThat(db.jdbc.sql("SELECT t.compatibility_fingerprint FROM analysis_task t JOIN task_subscriber s "
        + "ON s.task_id = t.id WHERE t.compatibility_fingerprint LIKE ? ORDER BY 1").param("score:%:" + m2 + ":%")
        .query(String.class).list())
        .containsExactly("score:8:" + m2 + ":PROJECT:" + db.project1, "score:9:" + m2 + ":ORG");
    // A ticking clock: the two old ORG tasks for m1 also run and must not share an as_of.
    ScoringTask worker = new ScoringTask(db.jdbc, db.txm, engine, jobs, Clock.systemUTC());
    for (Lease lease; (lease = engine.claimNext("w", Duration.ofMinutes(5)).orElse(null)) != null; ) {
      worker.run(lease);
    }
    verifyNoInteractions(qwen);
    assertThat(db.count("technical_observation")).isEqualTo(observations);
    assertThat(db.jdbc.sql("SELECT DISTINCT scope_key FROM competency_score WHERE methodology_version_id = ? "
        + "ORDER BY 1").param(m2).query(String.class).list()).containsExactly("ORG", "PROJECT:" + db.project1);
    assertThat(List.of(status(m1), status(m2))).containsExactly("DRAFT", "ACTIVE");
  }
}
