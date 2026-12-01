package com.smg.scoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.assessment.TestRuns;
import com.smg.scoring.EvidenceController.Attribution;
import com.smg.scoring.EvidenceController.Contribution;
import com.smg.scoring.EvidenceController.Evidence;
import com.smg.scoring.EvidenceController.Item;
import com.smg.scoring.EvidenceController.Reference;
import com.smg.scoring.EvidenceController.Validation;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

/** The evidence API: observations behind a score with exact references, attribution, validation and availability. */
class EvidenceTest {
  final ScoringDb db = new ScoringDb();
  final EvidenceController controller = new EvidenceController(db.jdbc);
  long sql;
  long test;
  long other;

  @AfterEach
  void close() {
    db.close();
  }

  long score(long competency) {
    return db.jdbc.sql("SELECT id FROM competency_score WHERE developer_id = ? AND competency_id = ?")
        .params(db.ann, competency).query(Long.class).single();
  }

  void reference(long observation, String path, int from) {
    db.insert("INSERT INTO evidence_reference (observation_id, source_system, project_ref, object_external_id, "
        + "revision, path, line_from, line_to) VALUES (?, 'GITLAB', 'g/x', 'mr', 3, ?, ?, ?)", observation, path, from,
        from + 4);
  }

  /** o1 (g/a) and o2 (g/b) feed competency C; an unmapped claim in g/a feeds nothing. Scored for ann. */
  void scored() {
    long m = db.methodology();
    sql = db.observation(db.source(db.project1), "PARAMETERIZED_SQL", db.ann, 1, "VERIFIED");
    test = db.observation(db.source(db.project2), "UNIT_TEST_ADDED", db.ann, 0.8, "PARTIALLY_SUPPORTED");
    other = db.observation(db.source(db.project1), "LIBRARY_IMPORT", db.ann, 1, "VERIFIED");
    reference(sql, "src/B.java", 20);
    reference(sql, "src/A.java", 10);
    reference(other, "src/Other.java", 1);
    new ScoringTask(db.jdbc, db.txm, null, null, null, ScoringTaskTest.CLOCK).score(Methodology.load(db.jdbc, m),
        TestRuns.scoped(db.jdbc, 7), ScoringTaskTest.T1);
  }

  @Test
  void listsOnlyTheObservationsThatFedTheScoreWithTheirProvenance() {
    scored();
    long score = score(db.competencyC);
    Evidence e = controller.evidence(score, 0, 50);
    assertThat(e.scoreId()).isEqualTo(score);
    assertThat(e.total()).isEqualTo(2);
    assertThat(e.page()).isZero();
    assertThat(e.size()).isEqualTo(50);
    assertThat(e.rationale().path("technology").asString()).isEqualTo("JAVA");
    assertThat(e.items()).extracting(Item::observationId).containsExactly(sql, test);
    Item first = e.items().get(0);
    assertThat(first.claimType()).isEqualTo("PARAMETERIZED_SQL");
    assertThat(first.validation()).isEqualTo(new Validation("VERIFIED", "v1"));
    assertThat(first.attribution()).isEqualTo(new Attribution(db.ann, "AUTHOR", 1.0));
    assertThat(first.references()).containsExactly(new Reference("GITLAB", "g/x", "mr", 3, "src/A.java", 10, 14, true),
        new Reference("GITLAB", "g/x", "mr", 3, "src/B.java", 20, 24, true));
    assertThat(first.contributions()).containsExactly(new Contribution("C/A", 1.0));
    Item second = e.items().get(1);
    assertThat(second.validation()).isEqualTo(new Validation("PARTIALLY_SUPPORTED", "v1"));
    assertThat(second.attribution().confidence()).isEqualTo(0.8);
    assertThat(second.references()).isEmpty();
    assertThat(second.contributions()).extracting(Contribution::indicator).containsExactly("C/B");
  }

  @Test
  void aSourceWhoseProjectWentMissingKeepsItsReferenceFlaggedUnavailable() {
    scored();
    reference(test, "src/T.java", 1);
    db.jdbc.sql("UPDATE gitlab_project SET status = 'MISSING' WHERE id = ?").param(db.project2).update();
    List<Item> items = controller.evidence(score(db.competencyC), 0, 50).items();
    assertThat(items.get(0).references()).extracting(Reference::sourceAvailable).containsExactly(true, true);
    assertThat(items.get(1).references()).extracting(Reference::sourceAvailable, Reference::path)
        .containsExactly(org.assertj.core.groups.Tuple.tuple(false, "src/T.java"));
  }

  @Test
  void pagesOverObservationsAndAnEmptyPageStillReportsTheTotal() {
    scored();
    long score = score(db.competencyC);
    Evidence one = controller.evidence(score, 1, 1);
    assertThat(one.items()).extracting(Item::observationId).containsExactly(test);
    assertThat(one.total()).isEqualTo(2);
    Evidence beyond = controller.evidence(score, 2, 1);
    assertThat(beyond.items()).isEmpty();
    assertThat(beyond.total()).isEqualTo(2);
    assertThat(beyond.page()).isEqualTo(2);
    assertThat(controller.evidence(score, 1, 2).items()).isEmpty(); // the offset is page * size
    assertThat(controller.evidence(score, 0, 2).items()).hasSize(2);
  }

  @Test
  void aResultWithoutContributionsHasNoItems() {
    scored();
    db.jdbc.sql("UPDATE competency_score SET explanation_json = '{\"contributions\":[]}' WHERE id = ?")
        .param(score(db.competencyC)).update();
    Evidence e = controller.evidence(score(db.competencyC), 0, 50);
    assertThat(e.items()).isEmpty();
    assertThat(e.total()).isZero();
  }

  @Test
  void anUnknownResultIsNotFound() {
    assertThatThrownBy(() -> controller.evidence(999_999, 0, 50)).isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("404");
  }
}
