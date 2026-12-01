package com.smg.scoring;

import static org.assertj.core.api.Assertions.assertThat;

import com.smg.scoring.Methodology.Dimension;
import com.smg.scoring.Methodology.Params;
import com.smg.scoring.Scorer.Contribution;
import com.smg.scoring.Scorer.Result;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Sufficiency gate and proficiency arithmetic (DRD §8.3). */
class ScorerTest {
  static final Params P = Params.parse(ScoringDb.params(ScoringDb.RULES, ScoringDb.GATE, ScoringDb.WEIGHTS));

  static Contribution c(long id, String type, Dimension d, double value, long indicator, long source, boolean verified,
      double attribution) {
    return new Contribution(id, type, d, value, indicator, source, verified, attribution, ScoringTaskTest.T1);
  }

  static Params weights(String weights) {
    return Params.parse(ScoringDb.params(ScoringDb.RULES, ScoringDb.GATE, weights));
  }

  /** Exactly at every threshold: 2 indicators, depth 1 + 0.5 (partial), attribution 0.7, 2 sources, share 0.5. */
  static final List<Contribution> AT_THRESHOLD = List.of(
      c(1, "PARAMETERIZED_SQL", Dimension.RESILIENCE_SECURITY, 1, 10, 100, true, 0.7),
      c(2, "UNIT_TEST_ADDED", Dimension.VERIFICATION, 1, 11, 101, false, 0.7));

  @Test
  void gateMetWithAllCriteriaGivesAWeightedBoundedProficiency() {
    Result r = Scorer.score(List.of(c(1, "PARAMETERIZED_SQL", Dimension.RESILIENCE_SECURITY, 1, 10, 100, true, 1),
        c(2, "UNIT_TEST_ADDED", Dimension.VERIFICATION, 1, 11, 101, true, 1)), 2, "JAVA", P);
    assertThat(r.met()).isTrue();
    assertThat(r.state()).isEqualTo("VERIFIED");
    assertThat(r.proficiency()).hasToString("3.75"); // 0.25 x (2.5 + 2.5 + 0 + 10)
    assertThat(r.sufficiencyJson()).isEqualTo("{\"met\":true,\"strongSingle\":false,\"indicators\":2,\"depth\":2.0,"
        + "\"attribution\":1.0,\"sources\":2,\"verifiedShare\":1.0,\"failed\":[]}");
    assertThat(r.scoreJson()).isEqualTo("{\"experimental\":true,\"technology\":\"JAVA\",\"contributions\":[1,2],"
        + "\"dimensions\":{\"IMPLEMENTATION_DEPTH\":0.0,\"QUALITY\":0.0,\"VERIFICATION\":2.5,"
        + "\"RESILIENCE_SECURITY\":2.5,\"BREADTH\":10.0},\"weights\":{\"IMPLEMENTATION_DEPTH\":0.25,"
        + "\"VERIFICATION\":0.25,\"RESILIENCE_SECURITY\":0.25,\"BREADTH\":0.25}}");
  }

  @Test
  void exactlyAtEveryThresholdPassesWithPartialEvidence() {
    Result r = Scorer.score(AT_THRESHOLD, 4, "JAVA", P);
    assertThat(r.met()).isTrue();
    assertThat(r.state()).isEqualTo("PARTIAL");
    assertThat(r.proficiency()).hasToString("2.19"); // 0.25 x (2.5 + 1.25 + 0 + 5)
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "\"minIndicators\":2|\"minIndicators\":3|COVERAGE",
      "\"minDepth\":1.5|\"minDepth\":1.6|DEPTH",
      "\"minAttribution\":0.7|\"minAttribution\":0.71|ATTRIBUTION",
      "\"minSources\":2|\"minSources\":3|CORROBORATION",
      "\"minVerifiedShare\":0.5|\"minVerifiedShare\":0.6|EVIDENCE_QUALITY"})
  void eachFailedCriterionGivesInsufficientWithItsReasonAndNullProficiency(String from, String to, String reason) {
    Params p = Params.parse(ScoringDb.params(ScoringDb.RULES, ScoringDb.GATE.replace(from, to), ScoringDb.WEIGHTS));
    Result r = Scorer.score(AT_THRESHOLD, 4, "JAVA", p);
    assertThat(r.met()).isFalse();
    assertThat(r.proficiency()).isNull();
    assertThat(r.state()).isEqualTo("INSUFFICIENT");
    assertThat(r.sufficiencyJson()).contains("\"met\":false").endsWith("\"failed\":[\"" + reason + "\"]}");
    assertThat(r.scoreJson()).isEqualTo("{\"experimental\":true,\"technology\":\"JAVA\",\"contributions\":[1,2],"
        + "\"reason\":\"INSUFFICIENT_EVIDENCE\",\"failed\":[\"" + reason + "\"]}");
  }

  @Test
  void oneSubstantialStronglyVerifiedContributionQualifiesAlone() {
    Result r = Scorer.score(List.of(c(1, "KAFKA_MANUAL_COMMIT", Dimension.IMPLEMENTATION_DEPTH, 1.8, 10, 100, true,
        0.9)), 2, "JAVA", P);
    assertThat(r.met()).isTrue();
    assertThat(r.sufficiencyJson()).contains("\"strongSingle\":true").endsWith("\"failed\":[\"COVERAGE\","
        + "\"CORROBORATION\"]}");
    assertThat(r.proficiency()).hasToString("2.38"); // 0.25 x (min(10, 4.5) + 5)
  }

  @Test
  void aWeakOrOnlyPartiallySupportedSingleContributionDoesNotQualify() {
    assertThat(Scorer.score(List.of(c(1, "KAFKA_MANUAL_COMMIT", Dimension.IMPLEMENTATION_DEPTH, 1.79, 10, 100, true,
        0.9)), 2, "JAVA", P).met()).isFalse();
    assertThat(Scorer.score(List.of(c(1, "KAFKA_MANUAL_COMMIT", Dimension.IMPLEMENTATION_DEPTH, 4, 10, 100, false,
        0.9)), 2, "JAVA", P).met()).isFalse();
  }

  @Test
  void proficiencyIsBoundedAtTenAndCanBeZeroWhenSufficient() {
    Params rs = weights("{\"RESILIENCE_SECURITY\":1}");
    assertThat(Scorer.score(List.of(c(1, "PARAMETERIZED_SQL", Dimension.RESILIENCE_SECURITY, 4, 10, 100, true, 1)), 2,
        "JAVA", rs).proficiency()).hasToString("10.00");
    assertThat(Scorer.score(List.of(c(1, "PARAMETERIZED_SQL", Dimension.RESILIENCE_SECURITY, 5, 10, 100, true, 1)), 2,
        "JAVA", rs).proficiency()).hasToString("10.00");
    assertThat(Scorer.score(List.of(c(1, "PARAMETERIZED_SQL", Dimension.RESILIENCE_SECURITY, 5, 10, 100, true, 1)), 1,
        "JAVA", weights("{\"BREADTH\":2}")).proficiency()).hasToString("10.00"); // weights are normalised
    Result zero = Scorer.score(List.of(c(1, "PARAMETERIZED_SQL", Dimension.RESILIENCE_SECURITY, 5, 10, 100, true, 1)),
        2, "JAVA", weights("{\"QUALITY\":1}"));
    assertThat(zero.proficiency()).hasToString("0.00");
    assertThat(zero.state()).isEqualTo("VERIFIED");
  }

  @Test
  void repeatedEvidenceOfOneTypeHasDiminishingValueWhileOtherTypesGetSeparateCredit() {
    Params ver = weights("{\"VERIFICATION\":1}");
    List<Contribution> repeated = List.of(c(1, "UNIT_TEST_ADDED", Dimension.VERIFICATION, 1, 10, 100, true, 1),
        c(2, "UNIT_TEST_ADDED", Dimension.VERIFICATION, 1, 10, 101, true, 1),
        c(3, "UNIT_TEST_ADDED", Dimension.VERIFICATION, 1, 11, 102, true, 1));
    assertThat(Scorer.score(repeated, 2, "JAVA", ver).proficiency()).hasToString("4.38"); // 2.5 x 1.75
    List<Contribution> distinct = List.of(c(1, "UNIT_TEST_ADDED", Dimension.VERIFICATION, 1, 10, 100, true, 1),
        c(2, "KAFKA_MANUAL_COMMIT", Dimension.VERIFICATION, 1, 11, 101, true, 1));
    assertThat(Scorer.score(distinct, 2, "JAVA", ver).proficiency()).hasToString("5.00");
    List<Contribution> unordered = List.of(c(1, "UNIT_TEST_ADDED", Dimension.VERIFICATION, 0.6, 10, 100, true, 1),
        c(2, "UNIT_TEST_ADDED", Dimension.VERIFICATION, 2, 11, 101, true, 1));
    assertThat(Scorer.score(unordered, 2, "JAVA", ver).proficiency()).hasToString("5.75"); // 2.5 x (2 + 0.3)
  }
}
