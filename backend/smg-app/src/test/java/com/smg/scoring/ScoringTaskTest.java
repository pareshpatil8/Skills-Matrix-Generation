package com.smg.scoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.smg.assessment.TestRuns;
import com.smg.audit.AuditService;
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import com.smg.orchestration.TaskSpec;
import com.smg.publication.Publication;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

/** SCORE: mapping, contributions, gate and scores with the task's progress event in one transaction. */
class ScoringTaskTest {
  static final OffsetDateTime T1 = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
  static final OffsetDateTime T2 = T1.plusDays(1);
  static final Clock CLOCK = Clock.fixed(T1.toInstant(), ZoneOffset.UTC);

  final ScoringDb db = new ScoringDb();
  final TaskEngine engine = EngineFixture.engine(db.ds, Clock.systemUTC());
  final JobService jobs = new JobService(db.ds, db.txm, engine, mock(AuditService.class));
  final Publication publication = mock(Publication.class);
  final ScoringTask task = new ScoringTask(db.jdbc, db.txm, engine, jobs, publication, CLOCK);

  @AfterEach
  void close() {
    db.close();
  }

  static List<Integer> counts(ScoringTask.Scored scored) {
    return List.of(scored.scoreIds().size(), scored.insufficient());
  }

  List<Long> scoreIds() {
    return db.jdbc.sql("SELECT id FROM competency_score ORDER BY id").query(Long.class).list();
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
    task.submit(TestRuns.scoped(db.jdbc, 7), m, Set.of());
    Lease lease = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    assertThat(lease.fingerprint()).isEqualTo("score:7:" + m);
    task.run(lease);
    assertThat(db.jdbc.sql("SELECT state || ' ' || result_json FROM analysis_task WHERE id = ?").param(lease.taskId())
        .query(String.class).single()).isEqualTo("SUCCEEDED {\"scores\":4,\"insufficient\":3}");
    verify(publication).publish(7, m, T1, scoreIds());
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM progress_event WHERE run_id = 7 AND state_json LIKE "
        + "'%SUCCEEDED%'").query(Long.class).single()).isOne();
    assertThat(scores()).containsExactly("ann C test-7 " + m + " 3.75 VERIFIED", "ann D test-7 " + m + " NULL INSUFFICIENT",
        "bob C test-7 " + m + " NULL INSUFFICIENT", "bob D test-7 " + m + " NULL INSUFFICIENT");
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

  List<String> ecis() {
    return db.jdbc.sql("SELECT d.username || ' ' || c.code || ' ' || TO_CHAR(s.as_of, 'YYYY') || ' ' "
        + "|| COALESCE(TO_CHAR(s.proficiency), 'NULL') || ' ' || TO_CHAR(s.eci) FROM competency_score s "
        + "JOIN developer d ON d.id = s.developer_id JOIN competency c ON c.id = s.competency_id "
        + "ORDER BY s.as_of, d.username, c.code").query(String.class).list();
  }

  /** ECI and its five-dimension breakdown are written with each score; the run stamps as_of from the clock. */
  @Test
  void eciAndItsBreakdownArePersistedWithEachScore() {
    long m = db.methodology();
    evidence();
    task.submit(TestRuns.scoped(db.jdbc, 7), m, Set.of());
    task.run(engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow());
    assertThat(db.jdbc.sql("SELECT DISTINCT as_of FROM competency_score").query(LocalDateTime.class).single())
        .isEqualTo(T1.toLocalDateTime());
    // Ann C: (1 + 1 + 2/3 + 0.969 + 1) / 5; the others have one source each and are capped at 60.
    assertThat(ecis()).containsExactly("ann C 2026 3.75 92.71", "ann D 2026 NULL 60.00", "bob C 2026 NULL 60.00",
        "bob D 2026 NULL 60.00");
    assertThat(db.count("eci_breakdown")).isEqualTo(20);
    assertThat(db.jdbc.sql("SELECT e.code || ' ' || TO_CHAR(b.observed_value) || ' ' || COALESCE(b.cap_reason, '-') "
        + "FROM eci_breakdown b JOIN eci_dimension e ON e.id = b.dimension_id JOIN competency_score s "
        + "ON s.id = b.score_id JOIN developer d ON d.id = s.developer_id WHERE d.username = 'bob' "
        + "AND s.competency_id = ? ORDER BY e.id").param(db.competencyC).query(String.class).list())
        .containsExactly("EVIDENCE_COVERAGE .5000 -", "ATTRIBUTION_RELIABILITY .8000 -",
            "INDEPENDENT_CORROBORATION .3333 LIMITED_CORROBORATION", "RECENCY .9690 -", "VALIDATION_QUALITY 1.0000 -");
  }

  /** AT-11, FAT-12: years later the same evidence keeps its proficiency; only ECI (recency) drops. */
  @Test
  void agingLowersOnlyEciNeverProficiency() {
    long m = db.methodology();
    evidence();
    Clock later = Clock.offset(CLOCK, Duration.ofDays(5 * 365));
    ScoringTask agedTask = new ScoringTask(db.jdbc, db.txm, engine, jobs, publication, later);
    task.submit(TestRuns.scoped(db.jdbc, 7), m, Set.of());
    task.run(engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow());
    agedTask.submit(TestRuns.scoped(db.jdbc, 8), m, Set.of());
    agedTask.run(engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow());
    assertThat(ecis()).filteredOn(s -> s.startsWith("ann C")).containsExactly("ann C 2026 3.75 92.71",
        "ann C 2030 3.75 40.00");
    assertThat(db.jdbc.sql("SELECT b.cap_reason FROM eci_breakdown b JOIN competency_score s ON s.id = b.score_id "
        + "WHERE s.as_of > ? AND s.competency_id = ? AND s.developer_id = ? AND b.cap_reason IS NOT NULL")
        .params(T1.toLocalDateTime(), db.competencyC, db.ann).query(String.class).list()).containsExactly("STALE_EVIDENCE");
  }

  @Test
  void reScoringReusesMapsAndContributionsAndAppendsScores() {
    long m = db.methodology();
    evidence();
    Methodology method = Methodology.load(db.jdbc, m);
    long run = TestRuns.scoped(db.jdbc, 7);
    assertThat(counts(task.score(method, run, T1))).containsExactly(4, 3);
    assertThat(counts(task.score(method, run, T2))).containsExactly(4, 3);
    assertThat(db.count("observation_competency_map")).isEqualTo(3);
    assertThat(db.count("competency_contribution")).isEqualTo(5);
    assertThat(db.count("competency_score")).isEqualTo(8);
    assertThat(db.count("sufficiency_result")).isEqualTo(8);
  }

  /**
   * T46 (R6 #9): a rescore of the scope with unchanged inputs keeps every pair's score (no score, sufficiency or ECI
   * row); new evidence rescores only its pair.
   */
  @Test
  void aRescoreWithoutChangesKeepsTheScoresAndOnlyAChangedPairGetsANewOne() {
    long m = db.methodology();
    evidence();
    Methodology method = Methodology.load(db.jdbc, m);
    long run = TestRuns.scoped(db.jdbc, 7);
    List<Long> first = task.score(method, run, T1).scoreIds();
    long breakdowns = db.count("eci_breakdown");
    assertThat(task.score(method, run, T1.plusHours(1)).scoreIds()).isEqualTo(first); // same day: same recency
    assertThat(db.count("competency_score")).isEqualTo(4);
    assertThat(db.count("sufficiency_result")).isEqualTo(4);
    assertThat(db.count("eci_breakdown")).isEqualTo(breakdowns);
    db.observation(db.source(db.project1), "UNIT_TEST_ADDED", db.ann, 1, "VERIFIED");
    List<Long> third = task.score(method, run, T1.plusHours(2)).scoreIds();
    assertThat(db.count("competency_score")).isEqualTo(5);
    assertThat(third).hasSize(4).containsAll(first.subList(1, 4)).doesNotContain(first.get(0));
    assertThat(scores()).filteredOn(s -> s.startsWith("ann C")).containsExactly("ann C test-7 " + m + " 3.75 VERIFIED",
        "ann C test-7 " + m + " 4.06 VERIFIED");
  }

  /**
   * R6 #1: in an org-wide run, a canonical pair of a frozen member with no evidence left gets an INSUFFICIENT score
   * (no proficiency, no ECI), so publication moves the projection with a reason. A member outside the scope and a
   * narrower run leave such pairs alone.
   */
  @Test
  void anOrgWideRunRetiresCanonicalPairsLeftWithoutEvidence() {
    long m = db.methodology();
    Methodology method = Methodology.load(db.jdbc, m);
    db.observation(db.source(db.project1), "UNIT_TEST_ADDED", db.ann, 1, "VERIFIED");
    assertThat(counts(task.score(method, TestRuns.scoped(db.jdbc, 7), T1))).containsExactly(1, 1);
    long annC = db.jdbc.sql("SELECT id FROM competency_score").query(Long.class).single();
    for (long[] pair : new long[][] {{db.ann, db.competencyC}, {db.ann, db.competencyD}, {db.bob, db.competencyD}}) {
      db.jdbc.sql("INSERT INTO canonical_current_profile (config_id, developer_id, competency_id, score_id, run_id, "
          + "coverage_json, source_watermark, analysis_watermark, published_watermark) SELECT id, ?, ?, ?, 7, '{}', "
          + "?, ?, ? FROM canonical_profile_config WHERE status = 'ACTIVE'").params(pair[0], pair[1], annC, T1, T1, T1)
          .update();
    }
    long orgWide = TestRuns.scoped(db.jdbc, 8);
    db.jdbc.sql("DELETE FROM run_scope_developer WHERE run_id = 8 AND developer_id = ?").param(db.bob).update();
    when(publication.orgWide(orgWide)).thenReturn(true);
    assertThat(counts(task.score(method, orgWide, T2))).containsExactly(2, 2);
    assertThat(counts(task.score(method, orgWide, T2.plusHours(1)))).containsExactly(2, 2); // retired pairs stay retired
    assertThat(counts(task.score(method, TestRuns.scoped(db.jdbc, 9), T2.plusDays(1)))).containsExactly(1, 1);
    assertThat(scores()).containsExactly("ann C test-7 " + m + " NULL INSUFFICIENT",
        "ann C test-8 " + m + " NULL INSUFFICIENT", "ann D test-8 " + m + " NULL INSUFFICIENT",
        "ann C test-9 " + m + " NULL INSUFFICIENT");
    assertThat(db.jdbc.sql("SELECT COALESCE(TO_CHAR(s.eci), 'NULL') || ' ' || s.explanation_json || ' ' || r.met "
        + "|| ' ' || r.explanation_json FROM competency_score s JOIN sufficiency_result r ON r.scope_key = s.scope_key "
        + "AND r.developer_id = s.developer_id AND r.competency_id = s.competency_id AND r.as_of = s.as_of "
        + "WHERE s.competency_id = ?").param(db.competencyD).query(String.class).single())
        .isEqualTo("NULL {\"experimental\":true,\"technology\":\"SQL\",\"reason\":\"NO_EVIDENCE\",\"contributions\":[]} "
            + "0 {\"met\":false,\"failed\":[\"NO_EVIDENCE\"]}");
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM eci_breakdown b JOIN competency_score s ON s.id = b.score_id "
        + "WHERE s.competency_id = ?").param(db.competencyD).query(Long.class).single()).isZero();
  }

  /** DRD §8.2: an import or reference is not a validated claim, and counter-evidence has no rule: neither maps. */
  @Test
  void importsAndUnmappedClaimTypesNeverMap() {
    long m = db.methodology();
    long s = db.source(db.project1);
    db.observation(s, "LIBRARY_IMPORT", db.ann, 1, "VERIFIED");
    db.observation(s, "SQL_STRING_CONCATENATION", db.ann, 1, "VERIFIED");
    assertThat(counts(task.score(Methodology.load(db.jdbc, m), TestRuns.scoped(db.jdbc, 7), T1))).containsExactly(0, 0);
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
    task.score(Methodology.load(db.jdbc, m), TestRuns.scoped(db.jdbc, 7), T1);
    assertThat(db.jdbc.sql("SELECT DISTINCT observation_id FROM observation_competency_map").query(Long.class).list())
        .containsExactly(current);
  }

  /** R5 #5: revisions of one merge request are one source for CORROBORATION and ECI, not one per version. */
  @Test
  void revisionsOfOneSourceObjectCountAsOneSource() {
    long m = db.methodology();
    long s1 = db.source(db.project1);
    db.observation(s1, "PARAMETERIZED_SQL", db.ann, 1, "VERIFIED");
    db.observation(db.revision(s1), "UNIT_TEST_ADDED", db.ann, 1, "VERIFIED");
    task.score(Methodology.load(db.jdbc, m), TestRuns.scoped(db.jdbc, 7), T1);
    assertThat(db.jdbc.sql("SELECT explanation_json FROM sufficiency_result WHERE developer_id = ? AND competency_id = ?")
        .params(db.ann, db.competencyC).query(String.class).single()).contains("\"sources\":1");
  }

  /** Invariant 17: a methodology-only change re-scores from stored observations (Qwen: ScoringIsolationTest). */
  @Test
  void aMethodologyChangeReScoresWithZeroQwenCalls() {
    long m1 = db.methodology();
    long m2 = db.methodology("m2", ScoringDb.params(ScoringDb.RULES, ScoringDb.GATE, "{\"BREADTH\":1}"));
    evidence();
    long run = TestRuns.scoped(db.jdbc, 7);
    task.score(Methodology.load(db.jdbc, m1), run, T1);
    task.score(Methodology.load(db.jdbc, m2), run, T2);
    assertThat(db.count("task_attempt")).isZero();
    assertThat(db.count("observation_competency_map")).isEqualTo(3);
    assertThat(scores()).contains("ann C test-7 " + m1 + " 3.75 VERIFIED", "ann C test-7 " + m2 + " 10.00 VERIFIED");
  }

  /** Invariant 10: each run scope (scope_key) gets its own score. */
  @Test
  void differentScopesGiveSeparateScores() {
    long m = db.methodology();
    evidence();
    db.observation(db.source(db.project2), "KAFKA_MANUAL_COMMIT", db.ann, 1, "VERIFIED");
    Methodology method = Methodology.load(db.jdbc, m);
    task.score(method, TestRuns.scoped(db.jdbc, 7), T1);
    long project2Only = TestRuns.scoped(db.jdbc, 8);
    db.jdbc.sql("DELETE FROM run_scope_project WHERE run_id = 8 AND project_id = ?").param(db.project1).update();
    task.score(method, project2Only, T1);
    assertThat(scores()).filteredOn(s -> s.startsWith("ann C")).containsExactly("ann C test-7 " + m + " 5.00 VERIFIED",
        "ann C test-8 " + m + " 2.50 VERIFIED");
  }

  /** AT-03: only source events inside the run's window and before its cutoff, of its frozen developers, count. */
  @Test
  void onlyInWindowEvidenceOfFrozenMembersIsScored() {
    long m = db.methodology();
    evidence(); // all at EVENT_TIME
    long run = TestRuns.scoped(db.jdbc, 7);
    String window = "UPDATE assessment_run SET window_from = ?, source_cutoff = ? WHERE id = 7";
    db.jdbc.sql(window).params(ScoringDb.EVENT_TIME.plusSeconds(1), ScoringDb.EVENT_TIME.plusDays(1)).update();
    assertThat(counts(task.score(Methodology.load(db.jdbc, m), run, T1))).containsExactly(0, 0);
    db.jdbc.sql(window).params(ScoringDb.EVENT_TIME.minusDays(1), ScoringDb.EVENT_TIME.minusSeconds(1)).update();
    assertThat(counts(task.score(Methodology.load(db.jdbc, m), run, T1))).containsExactly(0, 0);
    db.jdbc.sql(window).params(ScoringDb.EVENT_TIME, ScoringDb.EVENT_TIME.plusDays(1)).update(); // from inclusive
    db.jdbc.sql("DELETE FROM run_scope_developer WHERE run_id = 7 AND developer_id = ?").param(db.bob).update();
    assertThat(counts(task.score(Methodology.load(db.jdbc, m), run, T1))).containsExactly(2, 1);
    db.jdbc.sql(window).params(null, ScoringDb.EVENT_TIME).update(); // all history, cutoff inclusive
    assertThat(counts(task.score(Methodology.load(db.jdbc, m), run, T2))).containsExactly(2, 1);
  }

  /** AT-03 on an empty scope: contributors found by attribution are frozen into the run, then scored. */
  @Test
  void aDynamicRunScoresTheContributorsFrozenAfterAttribution() {
    long m = db.methodology();
    long run = TestRuns.scoped(db.jdbc, 7);
    db.jdbc.sql("DELETE FROM run_scope_developer WHERE run_id = 7").update();
    db.jdbc.sql("UPDATE assessment_run SET members_frozen_at = NULL WHERE id = 7").update();
    evidence(); // collection and attribution: ann and bob contribute
    TestRuns.freezer(db.jdbc, db.txm, CLOCK).freezeContributors(run);
    assertThat(counts(task.score(Methodology.load(db.jdbc, m), run, T1))).containsExactly(4, 3);
    assertThat(scores()).extracting(s -> s.split(" ")[0]).containsOnly("ann", "bob");
  }

  /** SCORE waits (deferred, not failed) while the run's other work is unfinished; other runs' work does not count. */
  @Test
  void scoringWaitsForTheRunsOtherWork() {
    long m = db.methodology();
    evidence();
    long run = TestRuns.scoped(db.jdbc, 7);
    TestRuns.scoped(db.jdbc, 8);
    long analysis = jobs.submitOrAttach(run, new TaskSpec("ANALYZE", "a", 0, Set.of())).taskId();
    jobs.submitOrAttach(8, new TaskSpec("ANALYZE", "other", 0, Set.of()));
    db.jdbc.sql("UPDATE analysis_task SET priority = -1 WHERE task_type = 'ANALYZE'").update();
    task.submit(run, m, Set.of());
    Lease lease = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    task.run(lease);
    assertThat(db.jdbc.sql("SELECT state || ' ' || deferred_reason FROM analysis_task WHERE id = ?")
        .param(lease.taskId()).query(String.class).single()).isEqualTo("RETRY_WAIT waiting for the run's analysis");
    assertThat(db.count("competency_score")).isZero();
    db.jdbc.sql("UPDATE analysis_task SET state = 'CANCELED' WHERE id = ?").param(analysis).update();
    db.jdbc.sql("UPDATE analysis_task SET state = 'READY', lease_until = NULL WHERE id = ?").param(lease.taskId())
        .update();
    Lease again = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    assertThat(again.taskId()).isEqualTo(lease.taskId());
    task.run(again);
    assertThat(db.jdbc.sql("SELECT state FROM analysis_task WHERE id = ?").param(lease.taskId()).query(String.class)
        .single()).isEqualTo("SUCCEEDED");
    assertThat(db.count("competency_score")).isEqualTo(4);
  }

  @Test
  void aFailureBeforeCommitLeavesNoScoringRows() {
    TaskEngine failing = spy(engine);
    doThrow(new IllegalStateException("boom")).when(failing).complete(any(), anyString());
    ScoringTask t = new ScoringTask(db.jdbc, db.txm, failing, jobs, publication, CLOCK);
    long m = db.methodology();
    evidence();
    t.submit(TestRuns.scoped(db.jdbc, 7), m, Set.of());
    Lease lease = failing.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    assertThatThrownBy(() -> t.run(lease)).hasMessage("boom");
    for (String table : List.of("observation_competency_map", "competency_contribution", "sufficiency_result",
        "competency_score")) {
      assertThat(db.count(table)).as(table).isZero();
    }
  }

  /** CR-08: SCORE has no task dependency, so it still scores when a collection failed and orphaned extraction. */
  @Test
  void scoringRunsOnceTheRunsOtherWorkIsTerminalEvenWhenItFailed() {
    long m = db.methodology();
    evidence();
    long run = TestRuns.scoped(db.jdbc, 7);
    long collect = jobs.submitOrAttach(run, new TaskSpec("COLLECT", "c", 1, Set.of())).taskId();
    long extract = jobs.submitOrAttach(run, new TaskSpec("EXTRACT", "e", 1, Set.of(collect))).taskId();
    task.submit(run, m, Set.of());
    Lease c = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    assertThat(c.taskId()).isEqualTo(collect);
    engine.fail(c, "source down", false);
    assertThat(db.jdbc.sql("SELECT state FROM analysis_task WHERE id = ?").param(extract).query(String.class).single())
        .isEqualTo("FAILED_TERMINAL");
    Lease score = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    task.run(score);
    assertThat(db.jdbc.sql("SELECT state FROM analysis_task WHERE id = ?").param(score.taskId()).query(String.class)
        .single()).isEqualTo("SUCCEEDED");
    assertThat(db.count("competency_score")).isEqualTo(4);
    verify(publication).publish(7, m, T1, scoreIds());
  }

  /** Publication shares the SCORE transaction: if it fails, scores and the task completion roll back. */
  @Test
  void aFailedPublicationRollsBackTheScores() {
    long m = db.methodology();
    evidence();
    task.submit(TestRuns.scoped(db.jdbc, 7), m, Set.of());
    doThrow(new IllegalStateException("publish")).when(publication).publish(anyLong(), anyLong(), any(), anyList());
    Lease lease = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    assertThatThrownBy(() -> task.run(lease)).hasMessage("publish");
    assertThat(db.count("competency_score")).isZero();
    assertThat(db.jdbc.sql("SELECT state FROM analysis_task WHERE id = ?").param(lease.taskId()).query(String.class)
        .single()).isNotEqualTo("SUCCEEDED");
  }

  @Test
  void aRuleNamingAnUnknownIndicatorFails() {
    long m = db.methodology("bad", ScoringDb.params(ScoringDb.RULES.replace("C/B", "C/Z"), ScoringDb.GATE,
        ScoringDb.WEIGHTS));
    evidence();
    assertThatThrownBy(() -> task.score(Methodology.load(db.jdbc, m), TestRuns.scoped(db.jdbc, 7), T1))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("C/Z");
  }

  @Test
  void theScoreTaskIsKeyedByRunAndMethodologyAndWaitsForItsDependencies() {
    long run = TestRuns.scoped(db.jdbc, 7);
    long dep = jobs.submitOrAttach(run, new TaskSpec("EXTRACT", "x", 0, Set.of())).taskId();
    task.submit(run, 1, Set.of(dep));
    assertThat(db.jdbc.sql("SELECT compatibility_fingerprint || ' ' || state FROM analysis_task WHERE task_type = "
        + "'SCORE'").query(String.class).single()).isEqualTo("score:7:1 PENDING");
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
