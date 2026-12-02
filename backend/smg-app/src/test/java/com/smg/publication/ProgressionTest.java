package com.smg.publication;

import static com.smg.publication.PublicationDb.CUTOFF;
import static com.smg.publication.PublicationDb.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.evidence.SonarEvidence;
import com.smg.evidence.SonarFixture;
import com.smg.publication.ProgressionController.Change;
import com.smg.publication.ProgressionController.MethodologyBreak;
import com.smg.publication.ProgressionController.Point;
import com.smg.publication.PublicationController.Page;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.web.server.ResponseStatusException;

/** Change reasons on canonical replacement (invariant 6), AT-12, AT-13 and the progression read (PR-F031). */
class ProgressionTest {
  static final String ORG = "{\"months\":12}";
  static final OffsetDateTime T1 = OffsetDateTime.of(2026, 6, 1, 1, 0, 0, 0, ZoneOffset.UTC);
  final PublicationDb db = new PublicationDb();
  final ProgressionController api = new ProgressionController(db.jdbc);
  final long[] scores = new long[5];
  final long[] runs = new long[5];

  @AfterEach
  void close() {
    db.close();
  }

  static OffsetDateTime t(int hour) {
    return T1.plusHours(hour);
  }

  long publish(int hour, long methodology, String scopeKey, String... tasks) {
    long run = db.run(ORG, "BASELINE", scopeKey, tasks.length == 0 ? new String[] {"SUCCEEDED"} : tasks);
    db.publish(run, methodology, t(hour));
    return run;
  }

  List<String> reasons() {
    return db.jdbc.sql("SELECT from_score_id || '>' || to_score_id || ' ' || reason FROM score_change_reason "
        + "ORDER BY id").query(String.class).list();
  }

  List<Long> snapshotScores(long run) {
    return db.jdbc.sql("SELECT x.score_id FROM snapshot_result x JOIN assessment_snapshot n ON n.id = x.snapshot_id "
        + "WHERE n.run_id = ? ORDER BY x.score_id").param(run).query(Long.class).list();
  }

  long snapshot(long run) {
    return db.count("SELECT id FROM assessment_snapshot WHERE run_id = ?", run);
  }

  /**
   * ann / competency A under the pilot methodology: a first score, a historical backfill (provisional run), a
   * correction, a new demonstration and a recency-only rescore.
   */
  void history() {
    long c1 = db.contribution(db.observation(CUTOFF.minusDays(30), null), db.ann, db.competencyA, db.pilot);
    long o1 = db.jdbc.sql("SELECT m.observation_id FROM competency_contribution c JOIN observation_competency_map m "
        + "ON m.id = c.map_id WHERE c.id = ?").param(c1).query(Long.class).single();
    scores[0] = db.scoreWith(db.ann, db.competencyA, "k", db.pilot, t(0), c1);
    runs[0] = publish(0, db.pilot, "k");
    long c2 = db.contribution(db.observation(CUTOFF.minusDays(60), null), db.ann, db.competencyA, db.pilot);
    scores[1] = db.scoreWith(db.ann, db.competencyA, "k", db.pilot, t(1), c1, c2);
    runs[1] = publish(1, db.pilot, "k", "SUCCEEDED", "FAILED_TERMINAL");
    long c3 = db.contribution(db.observation(CUTOFF.minusDays(30), o1), db.ann, db.competencyA, db.pilot);
    scores[2] = db.scoreWith(db.ann, db.competencyA, "k", db.pilot, t(2), c2, c3);
    runs[2] = publish(2, db.pilot, "k");
    long c4 = db.contribution(db.observation(CUTOFF, null), db.ann, db.competencyA, db.pilot);
    scores[3] = db.scoreWith(db.ann, db.competencyA, "k", db.pilot, t(3), c2, c3, c4);
    runs[3] = publish(3, db.pilot, "k");
    scores[4] = db.scoreWith(db.ann, db.competencyA, "k", db.pilot, t(4), c2, c3, c4);
    runs[4] = publish(4, db.pilot, "k");
  }

  @Test
  void eachReplacementRecordsItsReasonAndTheFirstPublicationNone() {
    history();
    assertThat(reasons()).containsExactly(
        scores[0] + ">" + scores[1] + " HISTORICAL_BACKFILL",
        scores[1] + ">" + scores[2] + " EVIDENCE_CORRECTION",
        scores[2] + ">" + scores[3] + " NEW_DEMONSTRATION",
        scores[3] + ">" + scores[4] + " RECENCY_CONFIDENCE_ONLY");
    assertThat(db.count("SELECT COUNT(*) FROM score_change_reason WHERE created_at = ?", NOW)).isEqualTo(4);
    assertThat(db.count("SELECT COUNT(*) FROM method_comparison_marker")).isZero();
  }

  /** AT-12: the backfill refreshes the current profile, labels the change, and leaves the first snapshot intact. */
  @Test
  void aBackfillLeavesTheOriginalSnapshotUnchanged() {
    history();
    assertThat(snapshotScores(runs[0])).containsExactly(scores[0]);
    assertThat(snapshotScores(runs[1])).containsExactly(scores[1]);
    assertThat(db.jdbc.sql("SELECT explanation_json FROM competency_score WHERE id = ?").param(scores[0])
        .query(String.class).single()).isEqualTo("{\"contributions\":["
            + db.count("SELECT MIN(id) FROM competency_contribution") + "]}");
    assertThat(db.count("SELECT score_id FROM canonical_current_profile")).isEqualTo(scores[4]);
  }

  /** An older analysis does not move the projection, so it records no reason. */
  @Test
  void anOlderPublicationRecordsNothing() {
    history();
    long older = db.scoreWith(db.ann, db.competencyA, "k", db.pilot, t(-1));
    publish(-1, db.pilot, "k");
    assertThat(reasons()).hasSize(4);
    assertThat(db.count("SELECT score_id FROM canonical_current_profile")).isEqualTo(scores[4]);
  }

  @Test
  void aLateSonarFindingIsLabelled() {
    long first = db.scoreWith(db.ann, db.competencyA, "k", db.pilot, t(0));
    publish(0, db.pilot, "k");
    long sonar = db.contribution(db.sonarObservation(CUTOFF.minusDays(1)), db.ann, db.competencyA, db.pilot);
    long second = db.scoreWith(db.ann, db.competencyA, "k", db.pilot, t(1), sonar);
    publish(1, db.pilot, "k");
    assertThat(reasons()).containsExactly(first + ">" + second + " LATE_SONAR_FINDING");
  }

  /** T41: an observation the Sonar rules derive from a late-collected fixed issue is labelled on republication. */
  @Test
  void aLateSonarFixDerivedByTheRulesIsLabelled() {
    long first = db.scoreWith(db.ann, db.competencyA, "k", db.pilot, t(0));
    publish(0, db.pilot, "k");
    SonarFixture sonar = new SonarFixture(db.jdbc, db.project, "sq");
    sonar.mergeRequest(SonarFixture.mr("merged", SonarFixture.SHA, null, SonarFixture.SHA), db.ann);
    sonar.analysis("A1", CUTOFF.minusDays(1), SonarFixture.SHA);
    sonar.revision(SonarFixture.fixed("I1", "BUG", "bob@x", CUTOFF.minusDays(1)), CUTOFF.minusDays(1));
    assertThat(new SonarEvidence(db.jdbc, new DataSourceTransactionManager(db.ds)).observe()).isOne();
    long observation = db.count("SELECT id FROM technical_observation WHERE claim_type = 'SONAR_RELIABILITY_FIX'");
    long sonarContribution = db.contribution(observation, db.ann, db.competencyA, db.pilot);
    long second = db.scoreWith(db.ann, db.competencyA, "k", db.pilot, t(1), sonarContribution);
    publish(1, db.pilot, "k");
    assertThat(reasons()).containsExactly(first + ">" + second + " LATE_SONAR_FINDING");
  }

  @Test
  void aDifferentScopeKeyIsAScopeChange() {
    long first = db.scoreWith(db.ann, db.competencyA, "k", db.pilot, t(0));
    publish(0, db.pilot, "k");
    long second = db.scoreWith(db.ann, db.competencyA, "k2", db.pilot, t(1));
    publish(1, db.pilot, "k2");
    assertThat(reasons()).containsExactly(first + ">" + second + " SCOPE_CHANGE");
  }

  /**
   * AT-13: moving to a new methodology labels each change and marks the new snapshot once per old methodology;
   * earlier snapshots keep their results and get no marker.
   */
  @Test
  void aMethodologyChangeMarksTheNewSnapshotAndLeavesHistoryUnchanged() {
    long m2 = db.methodology("m2", false);
    long m3 = db.methodology("m3", false);
    long annA = db.scoreWith(db.ann, db.competencyA, "k", db.pilot, t(0));
    long annB = db.scoreWith(db.ann, db.competencyB, "k", db.pilot, t(0));
    long first = publish(0, db.pilot, "k");
    long bobA = db.scoreWith(db.bob, db.competencyA, "k", m2, t(1));
    long second = publish(1, m2, "k");
    long[] next = {db.scoreWith(db.ann, db.competencyA, "k", m3, t(2)),
        db.scoreWith(db.ann, db.competencyB, "k", m3, t(2)), db.scoreWith(db.bob, db.competencyA, "k", m3, t(2))};
    long third = publish(2, m3, "k");
    assertThat(reasons()).containsExactlyInAnyOrder(annA + ">" + next[0] + " METHODOLOGY_CHANGE",
        annB + ">" + next[1] + " METHODOLOGY_CHANGE", bobA + ">" + next[2] + " METHODOLOGY_CHANGE");
    assertThat(db.jdbc.sql("SELECT snapshot_id || ' ' || old_methodology_id || ' ' || new_methodology_id FROM "
        + "method_comparison_marker ORDER BY old_methodology_id").query(String.class).list())
        .containsExactly(snapshot(third) + " " + db.pilot + " " + m3, snapshot(third) + " " + m2 + " " + m3);
    assertThat(snapshotScores(first)).containsExactly(annA, annB);
    assertThat(snapshotScores(second)).containsExactly(bobA);
  }

  @Test
  void progressionShowsValuesReasonsBreaksAndEvidenceLinks() {
    history();
    long m2 = db.methodology("m2", false);
    long insufficient = db.score(db.ann, db.competencyA, "k", m2, t(5), "INSUFFICIENT");
    long last = publish(5, m2, "k");
    db.scoreWith(db.ann, db.competencyB, "k", db.pilot, t(6)); // other competency: not in the series
    publish(6, db.pilot, "k");
    Page<Point> page = api.progression(db.ann, db.competencyA, null, 0, 50);
    assertThat(page.total()).isEqualTo(6);
    assertThat(page.items()).extracting(Point::scoreId).containsExactly(scores[0], scores[1], scores[2], scores[3],
        scores[4], insufficient);
    assertThat(page.items()).extracting(Point::provisional).containsExactly(false, true, false, false, false, false);
    Point first = page.items().get(0);
    assertThat(first.snapshotId()).isEqualTo(snapshot(runs[0]));
    assertThat(first.runId()).isEqualTo(runs[0]);
    assertThat(first.finalizedAt().toInstant()).isEqualTo(NOW.toInstant());
    assertThat(first.evidenceState()).isEqualTo("VERIFIED");
    assertThat(first.proficiency()).isEqualByComparingTo(new BigDecimal("5"));
    assertThat(first.eci()).isEqualByComparingTo(new BigDecimal("50"));
    assertThat(first.insufficientReason()).isNull();
    assertThat(first.methodologyId()).isEqualTo(db.pilot);
    assertThat(first.scopeKey()).isEqualTo("k");
    assertThat(first.asOf()).isEqualTo(t(0));
    assertThat(first.changes()).isEmpty();
    assertThat(first.methodologyBreaks()).isEmpty();
    assertThat(first.evidence()).isEqualTo("/api/v1/competency-results/" + scores[0] + "/evidence");
    assertThat(page.items().get(1).changes()).containsExactly(new Change(scores[0], "HISTORICAL_BACKFILL"));
    assertThat(page.items().get(4).changes()).containsExactly(new Change(scores[3], "RECENCY_CONFIDENCE_ONLY"));
    Point broken = page.items().get(5);
    assertThat(broken.snapshotId()).isEqualTo(snapshot(last));
    assertThat(broken.proficiency()).isNull();
    assertThat(broken.insufficientReason()).isEqualTo("INSUFFICIENT_EVIDENCE");
    assertThat(broken.changes()).containsExactly(new Change(scores[4], "METHODOLOGY_CHANGE"));
    assertThat(broken.methodologyBreaks()).containsExactly(new MethodologyBreak(db.pilot, m2));
    Page<Point> second = api.progression(db.ann, db.competencyA, null, 1, 4);
    assertThat(second.items()).extracting(Point::scoreId).containsExactly(scores[4], insufficient);
    assertThat(second.total()).isEqualTo(6);
    assertThat(second.page()).isEqualTo(1);
    assertThat(second.size()).isEqualTo(4);
  }

  /**
   * R6 #4: canonical snapshots by default, one scope's on request; a break wherever the methodology changes between
   * consecutive points, also in a narrower series (no marker there) and across a page edge.
   */
  @Test
  void progressionShowsOneSeriesAndBreaksWheneverTheMethodologyChanges() {
    long m2 = db.methodology("m2", false);
    long first = db.score(db.ann, db.competencyA, "k", db.pilot, t(0), "VERIFIED");
    long canonicalRun = publish(0, db.pilot, "k");
    long scoped1 = db.score(db.ann, db.competencyA, "team", db.pilot, t(1), "VERIFIED");
    long team = db.run(ORG, "TARGETED_DELTA", "team", "SUCCEEDED");
    db.publish(team, db.pilot, t(1));
    long scoped2 = db.score(db.ann, db.competencyA, "team", m2, t(2), "VERIFIED");
    db.publish(db.run(ORG, "TARGETED_DELTA", "team", "SUCCEEDED"), m2, t(2));
    long last = db.score(db.ann, db.competencyA, "k", m2, t(3), "VERIFIED");
    publish(3, m2, "k");
    assertThat(db.jdbc.sql("SELECT canonical FROM assessment_snapshot WHERE run_id IN (?, ?) ORDER BY run_id")
        .params(canonicalRun, team).query(Integer.class).list()).containsExactly(1, 0);
    Page<Point> canonical = api.progression(db.ann, db.competencyA, null, 0, 50);
    assertThat(canonical.total()).isEqualTo(2);
    assertThat(canonical.items()).extracting(Point::scoreId).containsExactly(first, last);
    assertThat(canonical.items()).extracting(Point::methodologyBreaks).containsExactly(List.of(),
        List.of(new MethodologyBreak(db.pilot, m2)));
    Page<Point> scoped = api.progression(db.ann, db.competencyA, "team", 0, 50);
    assertThat(scoped.total()).isEqualTo(2);
    assertThat(scoped.items()).extracting(Point::scoreId).containsExactly(scoped1, scoped2);
    assertThat(scoped.items()).extracting(Point::methodologyBreaks).containsExactly(List.of(),
        List.of(new MethodologyBreak(db.pilot, m2)));
    assertThat(api.progression(db.ann, db.competencyA, "team", 0, 1).items()).extracting(Point::methodologyBreaks)
        .containsExactly(List.of());
    Page<Point> edge = api.progression(db.ann, db.competencyA, "team", 1, 1);
    assertThat(edge.items()).extracting(Point::scoreId).containsExactly(scoped2);
    assertThat(edge.items()).extracting(Point::methodologyBreaks)
        .containsExactly(List.of(new MethodologyBreak(db.pilot, m2)));
    assertThat(api.progression(db.ann, db.competencyA, "team", 2, 1).items()).isEmpty();
    assertThat(api.progression(db.ann, db.competencyA, "none", 0, 1).items()).isEmpty();
  }

  @Test
  void anEmptySeriesAndAnUnknownDeveloper() {
    Page<Point> empty = api.progression(db.bob, db.competencyA, null, 0, 10);
    assertThat(empty.items()).isEmpty();
    assertThat(empty.total()).isZero();
    assertThatThrownBy(() -> api.progression(-1, db.competencyA, null, 0, 10)).isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("404");
  }
}
