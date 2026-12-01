package com.smg.publication;

import static com.smg.publication.PublicationDb.CUTOFF;
import static com.smg.publication.PublicationDb.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.publication.PublicationController.Current;
import com.smg.publication.PublicationController.Page;
import com.smg.publication.PublicationController.Result;
import com.smg.publication.PublicationController.RunResults;
import com.smg.publication.PublicationController.Snapshot;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

/** Read model: canonical with labels and watermarks, scoped run results, snapshots; paging and filters. */
class PublicationControllerTest {
  static final OffsetDateTime T1 = OffsetDateTime.of(2026, 6, 1, 10, 0, 0, 0, ZoneOffset.UTC);
  final PublicationDb db = new PublicationDb();
  final PublicationController api = new PublicationController(db.jdbc);
  long run;
  long annA;
  long bobA;
  long annB;

  /** Org-wide run: ann A (verified), bob A (insufficient), ann B (verified, non-experimental methodology). */
  void publishOrgWide() {
    long plain = db.methodology("plain", false);
    run = db.run("{\"months\":12}", "BASELINE", "k", "SUCCEEDED");
    annA = db.score(db.ann, db.competencyA, "k", db.pilot, T1, "VERIFIED");
    bobA = db.score(db.bob, db.competencyA, "k", db.pilot, T1, "INSUFFICIENT");
    db.publish(run, db.pilot, T1);
    long second = db.run("{\"months\":12}", "RESCORE", "k", "SUCCEEDED");
    annB = db.score(db.ann, db.competencyB, "k", plain, T1, "VERIFIED");
    db.publish(second, plain, T1);
  }

  @AfterEach
  void close() {
    db.close();
  }

  @Test
  void currentProfileShowsLabelsWatermarksAndNoNumberForInsufficient() {
    publishOrgWide();
    Page<Current> all = api.current(null, null, 0, 50);
    assertThat(all.total()).isEqualTo(3);
    assertThat(all.items()).extracting(c -> c.result().scoreId()).containsExactly(annA, annB, bobA);
    Current a = all.items().get(0);
    assertThat(a.result()).isEqualTo(new Result(annA, db.ann, "ann", db.competencyA, a.result().competency(),
        "VERIFIED", new BigDecimal("3.75"), new BigDecimal("40.00"), null, db.pilot, true, T1));
    assertThat(a.result().competency()).isNotBlank();
    assertThat(a.runId()).isEqualTo(run);
    assertThat(a.publicationState()).isEqualTo("FINALIZED");
    assertThat(a.provisional()).isFalse();
    assertThat(a.coverage().path("executionState").asString()).isEqualTo("SUCCEEDED");
    assertThat(a.sourceWatermark().toInstant()).isEqualTo(CUTOFF.toInstant());
    assertThat(a.analysisWatermark().toInstant()).isEqualTo(T1.toInstant());
    assertThat(a.publishedWatermark().toInstant()).isEqualTo(NOW.toInstant());
    assertThat(all.items().get(1).result().experimental()).isFalse();
    Result bob = all.items().get(2).result();
    assertThat(bob.proficiency()).isNull();
    assertThat(bob.evidenceState()).isEqualTo("INSUFFICIENT");
    assertThat(bob.insufficientReason()).isEqualTo("INSUFFICIENT_EVIDENCE");
  }

  @Test
  void currentProfileFiltersAndPages() {
    publishOrgWide();
    assertThat(api.current(db.ann, null, 0, 50).items()).extracting(c -> c.result().scoreId())
        .containsExactly(annA, annB);
    assertThat(api.current(null, db.competencyA, 0, 50).items()).extracting(c -> c.result().scoreId())
        .containsExactly(annA, bobA);
    Page<Current> both = api.current(db.ann, db.competencyB, 0, 50);
    assertThat(both.items()).extracting(c -> c.result().scoreId()).containsExactly(annB);
    assertThat(both.total()).isOne();
    Page<Current> second = api.current(null, null, 1, 2);
    assertThat(second.items()).extracting(c -> c.result().scoreId()).containsExactly(bobA);
    assertThat(second.total()).isEqualTo(3);
    assertThat(second.page()).isOne();
    assertThat(second.size()).isEqualTo(2);
    db.jdbc.sql("UPDATE canonical_profile_config SET status = 'RETIRED', active_slot = NULL").update();
    assertThat(api.current(null, null, 0, 50).items()).isEmpty();
  }

  @Test
  void aProvisionalRunsResultsAreLabelled() {
    long partial = db.run("{\"months\":12}", "BASELINE", "p", "RUNNING");
    long s = db.score(db.ann, db.competencyA, "p", db.pilot, T1, "VERIFIED");
    db.publish(partial, db.pilot, T1);
    RunResults r = api.runResults(partial, 0, 50);
    assertThat(r.runId()).isEqualTo(partial);
    assertThat(r.scopeKey()).isEqualTo("p");
    assertThat(r.executionState()).isEqualTo("RUNNING");
    assertThat(r.publicationState()).isEqualTo("PARTIALLY_PUBLISHED");
    assertThat(r.provisional()).isTrue();
    assertThat(r.coverage().path("executionState").asString()).isEqualTo("RUNNING");
    assertThat(r.coverage().path("tasks").asInt()).isOne();
    assertThat(r.results().items()).extracting(Result::scoreId).containsExactly(s);
    assertThat(r.results().items().get(0).experimental()).isTrue();
    // A provisional run's row in the projection (written before a later publication) keeps the label.
    db.jdbc.sql("INSERT INTO canonical_current_profile (config_id, developer_id, competency_id, score_id, run_id, "
        + "coverage_json, source_watermark, analysis_watermark, published_watermark) SELECT id, ?, ?, ?, ?, '{}', ?, ?, ? "
        + "FROM canonical_profile_config").params(db.ann, db.competencyA, s, partial, T1, T1, T1).update();
    assertThat(api.current(null, null, 0, 50).items().get(0).provisional()).isTrue();
  }

  @Test
  void finalizedRunResultsAndSnapshotsArePaged() {
    publishOrgWide();
    RunResults r = api.runResults(run, 0, 1);
    assertThat(r.provisional()).isFalse();
    assertThat(r.results().items()).extracting(Result::scoreId).containsExactly(annA);
    assertThat(r.results().total()).isEqualTo(2);
    assertThat(api.runResults(run, 1, 1).results().items()).extracting(Result::scoreId).containsExactly(bobA);
    Page<Snapshot> snaps = api.snapshots(0, 50);
    assertThat(snaps.total()).isEqualTo(2);
    Snapshot newest = snaps.items().get(0);
    assertThat(newest.runId()).isGreaterThan(run); // same finalized_at: newest id first
    assertThat(newest.scopeFingerprint()).isEqualTo("k");
    assertThat(newest.sourceCutoff().toInstant()).isEqualTo(CUTOFF.toInstant());
    assertThat(newest.finalizedAt().toInstant()).isEqualTo(NOW.toInstant());
    assertThat(newest.coverage().path("tasks").asInt()).isOne();
    Snapshot first = snaps.items().get(1);
    assertThat(first.runId()).isEqualTo(run);
    assertThat(first.methodologyId()).isEqualTo(db.pilot);
    assertThat(api.snapshots(1, 1).items()).extracting(Snapshot::id).containsExactly(first.id());
    Page<Result> results = api.snapshotResults(first.id(), 0, 50);
    assertThat(results.items()).extracting(Result::scoreId).containsExactly(annA, bobA);
    assertThat(results.items()).extracting(Result::insufficientReason).containsExactly(null, "INSUFFICIENT_EVIDENCE");
  }

  @Test
  void unknownRunsAndSnapshotsAreNotFoundAndEmptyPagesAreEmpty() {
    assertThatThrownBy(() -> api.runResults(999, 0, 50)).isInstanceOfSatisfying(ResponseStatusException.class,
        e -> assertThat(e.getStatusCode().value()).isEqualTo(404));
    assertThatThrownBy(() -> api.snapshotResults(999, 0, 50)).isInstanceOfSatisfying(ResponseStatusException.class,
        e -> assertThat(e.getStatusCode().value()).isEqualTo(404));
    long empty = db.run("{}", "BASELINE", "e", "SUCCEEDED");
    db.publish(empty, db.pilot, T1);
    assertThat(api.runResults(empty, 0, 50).results().items()).isEmpty();
    assertThat(api.current(null, null, 0, 50).total()).isZero();
  }
}
