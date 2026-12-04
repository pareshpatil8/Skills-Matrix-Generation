package com.smg.scoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.smg.assessment.TestRuns;
import com.smg.publication.Publication;
import com.smg.scoring.LevelDescriptors.LevelDescriptor;
import com.smg.scoring.ScoringController.EciRow;
import com.smg.scoring.ScoringController.EvidenceRef;
import com.smg.scoring.ScoringController.Explanation;
import com.smg.scoring.ScoringController.Method;
import java.math.BigDecimal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

/** The explanation shows proficiency or INSUFFICIENT, both breakdowns, the methodology and evidence references. */
class ExplanationTest {
  final ScoringDb db = new ScoringDb();
  final ScoringController controller = new ScoringController(db.jdbc, mock(MethodologyService.class));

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
        + "revision, path, line_from, line_to) VALUES (?, 'GITLAB', 'g/a', 'mr', 1, ?, ?, ?)", observation, path, from,
        from + 4);
  }

  @Test
  void explainsAScoredAndAnInsufficientResult() {
    long m = db.methodology();
    long o1 = db.observation(db.source(db.project1), "PARAMETERIZED_SQL", db.ann, 1, "VERIFIED");
    long o2 = db.observation(db.source(db.project1), "UNIT_TEST_ADDED", db.ann, 1, "VERIFIED");
    long other = db.observation(db.source(db.project1), "LIBRARY_IMPORT", db.ann, 1, "VERIFIED");
    reference(o1, "src/A.java", 10);
    reference(o2, "src/ATest.java", 3);
    reference(other, "src/Other.java", 1);
    // DEC-013: as_of is a zone-less key column holding UTC, whatever offset the caller's instant carries.
    new ScoringTask(db.jdbc, db.txm, null, null, mock(Publication.class), ScoringTaskTest.CLOCK).score(Methodology.load(db.jdbc, m), TestRuns.scoped(db.jdbc, 7),
        ScoringTaskTest.T1.withOffsetSameInstant(java.time.ZoneOffset.ofHours(5)));
    assertThat(db.jdbc.sql("SELECT DISTINCT as_of FROM sufficiency_result").query(java.time.LocalDateTime.class)
        .single()).isEqualTo(ScoringTaskTest.T1.toLocalDateTime());

    Explanation c = controller.explanation(score(db.competencyC));
    assertThat(c.scoreId()).isEqualTo(score(db.competencyC));
    assertThat(c.developerId()).isEqualTo(db.ann);
    assertThat(c.competency()).isEqualTo("C");
    assertThat(c.scopeKey()).isEqualTo("test-7");
    assertThat(c.asOf()).isEqualTo(ScoringTaskTest.T1);
    assertThat(c.evidenceState()).isEqualTo("VERIFIED");
    assertThat(c.proficiency()).isEqualByComparingTo("3.75");
    assertThat(c.insufficientReason()).isNull();
    assertThat(c.proficiencyBreakdown().path("dimensions").path("BREADTH").asDouble()).isEqualTo(10.0);
    assertThat(c.eci()).isEqualByComparingTo("92.71");
    assertThat(c.eciBreakdown()).hasSize(5).first().isEqualTo(new EciRow("EVIDENCE_COVERAGE",
        new BigDecimal("1.0000"), 1.0, null));
    assertThat(c.methodology()).isEqualTo(new Method(m, "m1", "DRAFT", true));
    assertThat(c.evidence()).containsExactly(new EvidenceRef(o1, "g/a", "mr", 1, "src/A.java", 10, 14),
        new EvidenceRef(o2, "g/a", "mr", 1, "src/ATest.java", 3, 7));

    Explanation d = controller.explanation(score(db.competencyD));
    assertThat(d.evidenceState()).isEqualTo("INSUFFICIENT");
    assertThat(d.proficiency()).isNull();
    assertThat(d.insufficientReason()).isEqualTo("INSUFFICIENT_EVIDENCE");
    assertThat(d.eci()).isEqualByComparingTo("60");
    assertThat(d.eciBreakdown()).filteredOn(r -> r.capReason() != null)
        .containsExactly(new EciRow("INDEPENDENT_CORROBORATION", new BigDecimal("0.3333"), 1.0,
            "LIMITED_CORROBORATION"));
    assertThat(d.evidence()).extracting(EvidenceRef::path).containsExactly("src/A.java");
    assertThat(d.level()).isNull();
    assertThat(c.level()).isEqualTo(new LevelDescriptor("*", 3, "Foundational",
        "Basic functioning implementations using established patterns"));
    // A JAVA-specific set (competency C's technology) overrides the generic anchors.
    LevelDescriptorsTest.set("JAVA").forEach(x -> db.insert("INSERT INTO level_descriptor (methodology_version_id, "
        + "technology_code, score_level, label, interpretation) VALUES (?, ?, ?, ?, ?)", m, x.technology(), x.level(),
        x.label(), x.interpretation()));
    assertThat(controller.explanation(score(db.competencyC)).level().label()).isEqualTo("JAVA3");
  }

  @Test
  void weightsComeFromTheTechnologyPolicyAndUnweightedDimensionsShowZero() {
    long m = db.methodology("tech", MethodologyTest.BASE.replace("\"eci\":{", "\"eci\":{\"SQL\":"
        + ScoringDb.ECI.replaceFirst("\\{\"EVIDENCE_COVERAGE\".*?}", "{\"RECENCY\":2}") + ","));
    db.observation(db.source(db.project1), "PARAMETERIZED_SQL", db.ann, 1, "VERIFIED");
    new ScoringTask(db.jdbc, db.txm, null, null, mock(Publication.class), ScoringTaskTest.CLOCK).score(Methodology.load(db.jdbc, m), TestRuns.scoped(db.jdbc, 7),
        ScoringTaskTest.T1);
    assertThat(controller.explanation(score(db.competencyD)).eciBreakdown()).extracting(EciRow::weight)
        .containsExactly(0.0, 0.0, 0.0, 2.0, 0.0);
  }

  @Test
  void anUnknownResultIsNotFound() {
    assertThatThrownBy(() -> controller.explanation(999_999)).isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("404");
  }
}
