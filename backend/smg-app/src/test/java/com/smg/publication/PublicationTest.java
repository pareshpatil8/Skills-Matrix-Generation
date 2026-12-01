package com.smg.publication;

import static com.smg.publication.PublicationDb.CUTOFF;
import static com.smg.publication.PublicationDb.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DuplicateKeyException;

/** Transactions 5 and 6: scoped results, canonical projection (org-wide only), snapshot, publication state. */
class PublicationTest {
  static final OffsetDateTime T1 = OffsetDateTime.of(2026, 6, 1, 10, 0, 0, 123_456_000, ZoneOffset.UTC);
  static final String ORG = "{\"months\":12}";
  final PublicationDb db = new PublicationDb();

  @AfterEach
  void close() {
    db.close();
  }

  Map<String, Object> run(long id) {
    return db.jdbc.sql("SELECT execution_state, publication_state FROM assessment_run WHERE id = ?").param(id).query()
        .singleRow();
  }

  List<Long> canonicalScores() {
    return db.jdbc.sql("SELECT score_id FROM canonical_current_profile ORDER BY developer_id, competency_id")
        .query(Long.class).list();
  }

  @Test
  void aSucceededOrgWideRunUpdatesTheProjectionAndIsFinalizedIntoASnapshot() {
    long run = db.run(ORG, "BASELINE", "k", "SUCCEEDED", "SUCCEEDED");
    long a = db.score(db.ann, db.competencyA, "k", db.pilot, T1, "VERIFIED");
    long b = db.score(db.bob, db.competencyA, "k", db.pilot, T1, "INSUFFICIENT");
    db.score(db.ann, db.competencyB, "k", db.pilot, T1.minusDays(1), "VERIFIED"); // an earlier scoring: not this run
    db.publish(run, db.pilot, T1);
    assertThat(run(run)).containsEntry("EXECUTION_STATE", "SUCCEEDED").containsEntry("PUBLICATION_STATE", "FINALIZED");
    assertThat(db.jdbc.sql("SELECT score_id FROM scoped_result WHERE run_id = ? ORDER BY score_id").param(run)
        .query(Long.class).list()).containsExactly(a, b);
    String coverage = "{\"executionState\":\"SUCCEEDED\",\"tasks\":2,\"succeeded\":2,\"failedTasks\":{},"
        + "\"limitedSources\":[]}";
    assertThat(db.jdbc.sql("SELECT run_id || ' ' || developer_id || ' ' || competency_id || ' ' || coverage_json "
        + "FROM canonical_current_profile WHERE score_id = ?").param(a).query(String.class).single())
        .isEqualTo(run + " " + db.ann + " " + db.competencyA + " " + coverage);
    assertThat(db.jdbc.sql("SELECT source_watermark, analysis_watermark, published_watermark FROM "
        + "canonical_current_profile WHERE score_id = ?").param(a).query((rs, n) -> List.of(
            rs.getObject(1, OffsetDateTime.class).toInstant(), rs.getObject(2, OffsetDateTime.class).toInstant(),
            rs.getObject(3, OffsetDateTime.class).toInstant())).single())
        .containsExactly(CUTOFF.toInstant(), T1.toInstant(), NOW.toInstant());
    assertThat(canonicalScores()).containsExactly(a, b);
    long snap = db.count("SELECT id FROM assessment_snapshot WHERE run_id = ?", run);
    assertThat(db.jdbc.sql("SELECT methodology_version_id || ' ' || scope_fingerprint || ' ' || coverage_json "
        + "FROM assessment_snapshot WHERE id = ?").param(snap).query(String.class).single())
        .isEqualTo(db.pilot + " k " + coverage);
    assertThat(db.jdbc.sql("SELECT source_cutoff, finalized_at FROM assessment_snapshot WHERE run_id = ?").param(run)
        .query((rs, n) -> List.of(rs.getObject(1, OffsetDateTime.class).toInstant(),
            rs.getObject(2, OffsetDateTime.class).toInstant())).single())
        .containsExactly(CUTOFF.toInstant(), NOW.toInstant());
    assertThat(db.jdbc.sql("SELECT score_id FROM snapshot_result WHERE snapshot_id = ? ORDER BY score_id")
        .param(snap).query(Long.class).list()).containsExactly(a, b);
    assertThat(db.jdbc.sql("SELECT event_type || ' ' || state_json FROM progress_event WHERE run_id = ?").param(run)
        .query(String.class).single()).isEqualTo("PUBLICATION {\"publicationState\":\"FINALIZED\","
            + "\"executionState\":\"SUCCEEDED\",\"results\":2}");
  }

  /** Newest analysis wins; an equal one replaces; an older publication never moves the projection back. */
  @Test
  void theProjectionMovesOnlyToNewerOrEqualAnalysis() {
    long m2 = db.methodology("m2", false);
    long m3 = db.methodology("m3", false);
    long first = db.run(ORG, "BASELINE", "k", "SUCCEEDED");
    db.score(db.ann, db.competencyA, "k", db.pilot, T1, "VERIFIED");
    db.publish(first, db.pilot, T1);
    long same = db.run(ORG, "RESCORE", "k", "SUCCEEDED");
    long equal = db.score(db.ann, db.competencyA, "k", m2, T1, "VERIFIED");
    db.publish(same, m2, T1);
    assertThat(canonicalScores()).containsExactly(equal);
    long late = db.run(ORG, "RESCORE", "k", "SUCCEEDED");
    db.score(db.ann, db.competencyA, "k", m3, T1.minusSeconds(1), "VERIFIED");
    db.publish(late, m3, T1.minusSeconds(1));
    assertThat(canonicalScores()).containsExactly(equal);
    assertThat(db.count("SELECT COUNT(*) FROM assessment_snapshot")).isEqualTo(3); // each finalized on its own
  }

  /** Invariant 10: a narrower scope, another window or a targeted run writes scoped results only. */
  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "{\"months\":12,\"groups\":[\"g\"]}|BASELINE",
      "{\"months\":12,\"projects\":[1]}|BASELINE",
      "{\"months\":12,\"developers\":[1]}|BASELINE",
      "{\"months\":12,\"excludeProjects\":[1]}|BASELINE",
      "{\"months\":12,\"excludeDevelopers\":[1]}|BASELINE",
      "{\"months\":6}|BASELINE",
      "{}|BASELINE",
      "{\"months\":12}|TARGETED_DELTA"})
  void aNarrowerScopeNeverTouchesTheCanonicalProfile(String scope, String type) {
    long run = db.run(scope, type, "k", "SUCCEEDED");
    long s = db.score(db.ann, db.competencyA, "k", db.pilot, T1, "VERIFIED");
    db.publish(run, db.pilot, T1);
    assertThat(canonicalScores()).isEmpty();
    assertThat(db.count("SELECT COUNT(*) FROM scoped_result WHERE run_id = ? AND score_id = ?", run, s)).isOne();
    assertThat(run(run)).containsEntry("PUBLICATION_STATE", "FINALIZED");
  }

  /** A config covering all history: no window is org-wide, a custom range is not. */
  @Test
  void anAllHistoryConfigMatchesOnlyAnUnwindowedScope() {
    db.jdbc.sql("UPDATE canonical_profile_config SET window_months = NULL").update();
    long custom = db.run("{\"from\":\"2025-01-01T00:00:00Z\"}", "BASELINE", "c", "SUCCEEDED");
    db.score(db.ann, db.competencyA, "c", db.pilot, T1, "VERIFIED");
    db.publish(custom, db.pilot, T1);
    assertThat(canonicalScores()).isEmpty();
    long all = db.run("{}", "BASELINE", "k", "SUCCEEDED");
    long s = db.score(db.ann, db.competencyA, "k", db.pilot, T1, "VERIFIED");
    db.publish(all, db.pilot, T1);
    assertThat(canonicalScores()).containsExactly(s);
  }

  @Test
  void withoutAnActiveConfigNothingIsCanonical() {
    db.jdbc.sql("UPDATE canonical_profile_config SET status = 'RETIRED', active_slot = NULL").update();
    long run = db.run(ORG, "BASELINE", "k", "SUCCEEDED");
    db.score(db.ann, db.competencyA, "k", db.pilot, T1, "VERIFIED");
    db.publish(run, db.pilot, T1);
    assertThat(canonicalScores()).isEmpty();
    assertThat(run(run)).containsEntry("PUBLICATION_STATE", "FINALIZED");
  }

  String publicationOfCanonical() {
    return db.jdbc.sql("SELECT r.publication_state FROM canonical_current_profile p JOIN assessment_run r "
        + "ON r.id = p.run_id").query(String.class).single();
  }

  /**
   * PR-F029: one ANALYZE part failed, so the run has limitations. Its validated scores are published as provisional
   * (PARTIALLY_PUBLISHED) on the scoped results and the canonical profile, with a coverage that names what failed, and
   * snapshotted with that coverage. A later complete run replaces them and clears the label.
   */
  @Test
  void aLimitedRunPublishesProvisionallyUntilACompleteRunReplacesIt() {
    long run = db.run(ORG, "BASELINE", "k", "COLLECT:SUCCEEDED", "ANALYZE:SUCCEEDED", "ANALYZE:FAILED_TERMINAL",
        "SCORE:SUCCEEDED");
    long s = db.score(db.ann, db.competencyA, "k", db.pilot, T1, "VERIFIED");
    db.publish(run, db.pilot, T1);
    assertThat(run(run)).containsEntry("EXECUTION_STATE", "SUCCEEDED_WITH_LIMITATIONS")
        .containsEntry("PUBLICATION_STATE", "PARTIALLY_PUBLISHED");
    assertThat(db.count("SELECT COUNT(*) FROM scoped_result WHERE run_id = ? AND score_id = ?", run, s)).isOne();
    assertThat(canonicalScores()).containsExactly(s);
    assertThat(publicationOfCanonical()).isEqualTo("PARTIALLY_PUBLISHED");
    String coverage = "{\"executionState\":\"SUCCEEDED_WITH_LIMITATIONS\",\"tasks\":4,\"succeeded\":3,"
        + "\"failedTasks\":{\"ANALYZE\":1},\"limitedSources\":[]}";
    assertThat(db.jdbc.sql("SELECT coverage_json FROM canonical_current_profile").query(String.class).single())
        .isEqualTo(coverage);
    assertThat(db.jdbc.sql("SELECT coverage_json FROM assessment_snapshot WHERE run_id = ?").param(run)
        .query(String.class).single()).isEqualTo(coverage);
    assertThat(db.count("SELECT COUNT(*) FROM snapshot_result")).isOne();

    long complete = db.run(ORG, "BASELINE", "k", "COLLECT:SUCCEEDED", "SCORE:SUCCEEDED");
    long later = db.score(db.ann, db.competencyA, "k", db.pilot, T1.plusDays(1), "VERIFIED");
    db.publish(complete, db.pilot, T1.plusDays(1));
    assertThat(canonicalScores()).containsExactly(later);
    assertThat(publicationOfCanonical()).isEqualTo("FINALIZED");
  }

  /** A run none of whose work succeeded publishes nothing, even though SCORE ran. */
  @Test
  void aFailedRunPublishesNothing() {
    long run = db.run(ORG, "BASELINE", "k", "COLLECT:FAILED_TERMINAL", "EXTRACT:FAILED_TERMINAL", "SCORE:SUCCEEDED");
    db.score(db.ann, db.competencyA, "k", db.pilot, T1, "VERIFIED");
    db.publish(run, db.pilot, T1);
    assertThat(run(run)).containsEntry("EXECUTION_STATE", "FAILED").containsEntry("PUBLICATION_STATE", "UNPUBLISHED");
    for (String table : List.of("scoped_result", "canonical_current_profile", "assessment_snapshot")) {
      assertThat(db.count("SELECT COUNT(*) FROM " + table)).as(table).isZero();
    }
    assertThat(db.jdbc.sql("SELECT state_json FROM progress_event WHERE run_id = ?").param(run).query(String.class)
        .single()).isEqualTo("{\"publicationState\":\"UNPUBLISHED\",\"executionState\":\"FAILED\",\"results\":0}");
  }

  /** PR-F029: an incomplete run publishes its validated results as provisional, never canonical or finalized. */
  @Test
  void anIncompleteRunIsPartiallyPublished() {
    long run = db.run(ORG, "BASELINE", "k", "SUCCEEDED");
    db.task(run, "RUNNING", "ACTIVE");
    long s = db.score(db.ann, db.competencyA, "k", db.pilot, T1, "VERIFIED");
    db.publish(run, db.pilot, T1);
    assertThat(run(run)).containsEntry("EXECUTION_STATE", "RUNNING")
        .containsEntry("PUBLICATION_STATE", "PARTIALLY_PUBLISHED");
    assertThat(db.count("SELECT COUNT(*) FROM scoped_result WHERE score_id = ?", s)).isOne();
    assertThat(canonicalScores()).isEmpty();
    assertThat(db.count("SELECT COUNT(*) FROM assessment_snapshot")).isZero();
    assertThat(db.jdbc.sql("SELECT state_json FROM progress_event WHERE run_id = ?").param(run).query(String.class)
        .single()).contains("PARTIALLY_PUBLISHED");
  }

  /** Invariant 5: a finalized run cannot be published again; its snapshot and results stay as they were. */
  @Test
  void aFinalizedRunCannotBeRepublished() {
    long run = db.run(ORG, "BASELINE", "k", "SUCCEEDED");
    db.score(db.ann, db.competencyA, "k", db.pilot, T1, "VERIFIED");
    db.publish(run, db.pilot, T1);
    List<Map<String, Object>> before = db.jdbc.sql("SELECT * FROM assessment_snapshot").query().listOfRows();
    assertThatThrownBy(() -> db.publish(run, db.pilot, T1)).isInstanceOf(DuplicateKeyException.class);
    assertThat(db.jdbc.sql("SELECT * FROM assessment_snapshot").query().listOfRows()).isEqualTo(before);
    assertThat(db.count("SELECT COUNT(*) FROM snapshot_result")).isOne();
  }

  @Test
  void publicationNeedsTheCallersTransaction() {
    long run = db.run(ORG, "BASELINE", "k", "SUCCEEDED");
    assertThatThrownBy(() -> db.publication.publish(run, db.pilot, T1)).isInstanceOf(IllegalStateException.class);
  }
}
