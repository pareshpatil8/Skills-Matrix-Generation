package com.smg.scoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.scoring.Methodology.Dimension;
import com.smg.scoring.Methodology.Params;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.JacksonException;

/** params_json is parsed strictly and validated; technology-specific gate and weights fall back to "*". */
class MethodologyTest {
  static final String BASE = ScoringDb.params(ScoringDb.RULES, ScoringDb.GATE, ScoringDb.WEIGHTS);

  @ParameterizedTest
  @ValueSource(strings = {
      "\"sufficiency\":{\"*\":=>\"sufficiency\":{\"J\":",
      "\"weights\":{\"*\":=>\"weights\":{\"J\":",
      "\"BREADTH\":0.25=>\"BREADTH\":-0.25",
      "0.25=>0",
      "\"partialFactor\":0.5=>\"partialFactor\":-0.1",
      "\"partialFactor\":0.5=>\"partialFactor\":1.1",
      "\"decay\":0.5=>\"decay\":-0.1",
      "\"decay\":0.5=>\"decay\":1",
      "\"pointsPerUnit\":2.5=>\"pointsPerUnit\":0",
      "\"claimType\":\"UNIT_TEST_ADDED\"=>\"claimType\":\"LIBRARY_IMPORT\"",
      "\"dimension\":\"VERIFICATION\"=>\"dimension\":\"BREADTH\"",
      "\"weight\":2=>\"weight\":0",
      "[\"C/B\"]=>[]",
      "\"dimension\":\"VERIFICATION\"=>\"dimension\":\"STYLE\"",
      "\"decay\":0.5=>\"decay\":0.5,\"x\":1",
      "\"decay\":0.5,=>",
      "\"experimental\":true=>\"experimental\":null",
      "\"eci\":{\"*\":=>\"eci\":{\"J\":",
      "\"EVIDENCE_COVERAGE\":1=>\"EVIDENCE_COVERAGE\":-1",
      "\"EVIDENCE_COVERAGE\":1=>\"STYLE\":1",
      "\"minVerifiedShare\":0.5,\"minAttribution\"=>\"minVerifiedShare\":-0.1,\"minAttribution\"",
      "\"minVerifiedShare\":0.5,\"minAttribution\"=>\"minVerifiedShare\":1.1,\"minAttribution\"",
      "\"minAttribution\":0.7,\"attributionCap\"=>\"minAttribution\":-0.1,\"attributionCap\"",
      "\"minAttribution\":0.7,\"attributionCap\"=>\"minAttribution\":1.1,\"attributionCap\"",
      "\"attributionCap\":50=>\"attributionCap\":-1",
      "\"attributionCap\":50=>\"attributionCap\":100.1",
      "\"corroborationCap\":60=>\"corroborationCap\":-1",
      "\"corroborationCap\":60=>\"corroborationCap\":100.1",
      "\"recencyCap\":40=>\"recencyCap\":-1",
      "\"recencyCap\":40=>\"recencyCap\":100.1",
      "\"minSources\":2,\"targetSources\":3=>\"minSources\":0,\"targetSources\":3",
      "\"targetSources\":3=>\"targetSources\":0",
      "\"horizonDays\":1000=>\"horizonDays\":0",
      "\"staleDays\":730=>\"staleDays\":0",
      "\"minIndicators\":2=>\"minIndicators\":0",
      "\"minDepth\":1.5=>\"minDepth\":-0.1",
      "\"minAttribution\":0.7,\"minSources\"=>\"minAttribution\":1.1,\"minSources\"",
      "\"minSources\":2,\"minVerifiedShare\"=>\"minSources\":0,\"minVerifiedShare\"",
      "\"minVerifiedShare\":0.5,\"strongValue\"=>\"minVerifiedShare\":-0.1,\"strongValue\"",
      "\"strongValue\":1.8=>\"strongValue\":0"})
  void invalidParamsAreRejected(String edit) {
    String[] e = edit.split("=>", -1);
    assertThat(BASE).contains(e[0]);
    assertThatThrownBy(() -> Params.parse(BASE.replace(e[0], e[1]))).isInstanceOf(JacksonException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"\"BREADTH\":0.25=>\"BREADTH\":0", "\"partialFactor\":0.5=>\"partialFactor\":0",
      "\"partialFactor\":0.5=>\"partialFactor\":1", "\"decay\":0.5=>\"decay\":0",
      "\"minVerifiedShare\":0.5,\"minAttribution\"=>\"minVerifiedShare\":0,\"minAttribution\"",
      "\"minVerifiedShare\":0.5,\"minAttribution\"=>\"minVerifiedShare\":1,\"minAttribution\"",
      "\"attributionCap\":50=>\"attributionCap\":0", "\"attributionCap\":50=>\"attributionCap\":100",
      "\"minSources\":2,\"targetSources\":3=>\"minSources\":1,\"targetSources\":1",
      "\"horizonDays\":1000=>\"horizonDays\":1", "\"staleDays\":730=>\"staleDays\":1",
      "\"RECENCY\":1=>\"RECENCY\":0",
      "\"minIndicators\":2=>\"minIndicators\":1", "\"minDepth\":1.5=>\"minDepth\":0",
      "\"minSources\":2,\"minVerifiedShare\"=>\"minSources\":1,\"minVerifiedShare\"",
      "\"strongValue\":1.8=>\"strongValue\":0.001"})
  void boundaryParamsAreAccepted(String edit) {
    String[] e = edit.split("=>", -1);
    assertThat(Params.parse(BASE.replace(e[0], e[1])).experimental()).isTrue();
  }

  @Test
  void gateAndWeightsAreTechnologySpecificWithADefault() {
    Params p = Params.parse(BASE.replace("\"sufficiency\":{", "\"sufficiency\":{\"SQL\":"
        + ScoringDb.GATE.replace("\"minSources\":2", "\"minSources\":1") + ",")
        .replace("\"weights\":{\"*\":", "\"weights\":{\"SQL\":{\"QUALITY\":1},\"*\":"));
    assertThat(p.gate("SQL").minSources()).isOne();
    assertThat(p.gate("JAVA").minSources()).isEqualTo(2);
    assertThat(p.weights("SQL")).containsOnlyKeys(Dimension.QUALITY);
    assertThat(p.weights("JAVA")).hasSize(4);
  }

  @Test
  void eciPolicyIsTechnologySpecificWithADefault() {
    Params p = Params.parse(BASE.replace("\"eci\":{", "\"eci\":{\"SQL\":" + ScoringDb.ECI.replace("\"staleDays\":730",
        "\"staleDays\":9") + ","));
    assertThat(p.eci("SQL").staleDays()).isEqualTo(9);
    assertThat(p.eci("JAVA").staleDays()).isEqualTo(730);
  }

  @Test
  void allWeightsZeroIsRejected() {
    String zero = BASE.replace(ScoringDb.ECI, ScoringDb.ECI.replaceFirst("\\{\"EVIDENCE_COVERAGE\".*?}",
        "{\"RECENCY\":0}"));
    assertThat(zero).isNotEqualTo(BASE);
    assertThatThrownBy(() -> Params.parse(zero)).isInstanceOf(JacksonException.class);
  }

  @Test
  void rulesMatchOnClaimTypeAndTechnology() {
    Params p = Params.parse(BASE);
    assertThat(p.rule("KAFKA_MANUAL_COMMIT", "language:java").orElseThrow().weight()).isEqualTo(2);
    assertThat(p.rule("KAFKA_MANUAL_COMMIT", "language:kotlin")).isEmpty();
    assertThat(p.rule("SQL_STRING_CONCATENATION", "language:java")).isEmpty();
  }

  /** F11: the seeded pilot methodology is a DRAFT labelled experimental, and its rules name pilot indicators. */
  @Test
  void pilotSeedIsAnExperimentalDraft() {
    try (ScoringDb db = new ScoringDb()) {
      long id = db.jdbc.sql("SELECT id FROM methodology_version WHERE status = 'DRAFT' AND name = "
          + "'Pilot methodology (EXPERIMENTAL)'").query(Long.class).single();
      Methodology m = Methodology.load(db.jdbc, id);
      assertThat(m.params().experimental()).isTrue();
      assertThat(m.params().eci("*").weights()).hasSize(5);
      assertThat(m.mappingRuleVersion()).isEqualTo("pilot-map-1");
      assertThat(db.jdbc.sql("SELECT name FROM taxonomy_version WHERE id = ?").param(m.taxonomyVersionId())
          .query(String.class).single()).isEqualTo("Pilot taxonomy (EXPERIMENTAL)");
      assertThat(db.jdbc.sql("SELECT COUNT(*) FROM competency_indicator i JOIN competency c ON c.id = i.competency_id "
          + "WHERE c.taxonomy_version_id = ? AND c.code || '/' || i.code IN ('JAVA_SPRING_BOOT_ENGINEERING/SECURITY', "
          + "'ORACLE_SQL_ENGINEERING/SQL_CORRECTNESS', 'JAVA_SPRING_BOOT_ENGINEERING/PRODUCTION_RESILIENCE', "
          + "'ANGULAR_ENGINEERING/TESTING')").param(m.taxonomyVersionId()).query(Long.class).single()).isEqualTo(4);
    }
  }
}
