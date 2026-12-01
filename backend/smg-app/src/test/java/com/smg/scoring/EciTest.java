package com.smg.scoring;

import static com.smg.scoring.Methodology.EciDimension.ATTRIBUTION_RELIABILITY;
import static com.smg.scoring.Methodology.EciDimension.EVIDENCE_COVERAGE;
import static com.smg.scoring.Methodology.EciDimension.INDEPENDENT_CORROBORATION;
import static com.smg.scoring.Methodology.EciDimension.RECENCY;
import static com.smg.scoring.Methodology.EciDimension.VALIDATION_QUALITY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.assertj.core.api.Assertions.within;

import com.smg.scoring.Methodology.Dimension;
import com.smg.scoring.Methodology.EciPolicy;
import com.smg.scoring.Scorer.Contribution;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ECI arithmetic (DRD §9.1). Policy: equal weights; verified share < 0.5 fails; attribution < 0.7 caps at 50; fewer
 * than 2 sources caps at 60; newest evidence older than 730 days caps at 40; corroboration full at 3 sources,
 * recency 0 at 1000 days.
 */
class EciTest {
  static final OffsetDateTime NOW = ScoringTaskTest.T1;
  static final EciPolicy P = ScorerTest.P.eci("*");

  static Contribution c(long indicator, long source, boolean verified, double attribution, OffsetDateTime time) {
    return new Contribution(source, "UNIT_TEST_ADDED", Dimension.VERIFICATION, 1, indicator, source, verified,
        attribution, time);
  }

  /** Two indicators of two, three sources, full attribution, all verified, current. */
  static List<Contribution> full(double attribution, OffsetDateTime time) {
    return List.of(c(1, 1, true, attribution, time), c(2, 2, true, attribution, time), c(2, 3, true, attribution, time));
  }

  static Eci.Result eci(List<Contribution> cs) {
    return Eci.score(cs, 2, P, NOW);
  }

  @Test
  void fullEvidenceIsOneHundredWithoutCaps() {
    Eci.Result r = eci(full(1, NOW));
    assertThat(r.eci()).hasToString("100.00");
    assertThat(r.observed()).containsOnlyKeys(Methodology.EciDimension.values()).allSatisfy((d, v) -> assertThat(v)
        .isEqualTo(1.0));
    assertThat(r.caps()).isEmpty();
  }

  @Test
  void dimensionsAreNormalizedAndWeighted() {
    Eci.Result r = eci(List.of(c(1, 1, true, 0.9, NOW.minusDays(100)), c(1, 2, false, 0.7, NOW.minusDays(500)),
        c(1, 2, true, 0.8, NOW.minusDays(400))));
    assertThat(r.observed().get(EVIDENCE_COVERAGE)).isEqualTo(0.5);
    assertThat(r.observed().get(ATTRIBUTION_RELIABILITY)).isCloseTo(0.8, within(1e-9));
    assertThat(r.observed().get(INDEPENDENT_CORROBORATION)).isCloseTo(2.0 / 3, within(1e-9));
    assertThat(r.observed().get(RECENCY)).isCloseTo(0.9, within(1e-9));
    assertThat(r.observed().get(VALIDATION_QUALITY)).isCloseTo(2.0 / 3, within(1e-9));
    // (0.5 + 0.8 + 0.6667 + 0.9 + 0.6667) / 5
    assertThat(r.eci()).hasToString("70.67");
    assertThat(r.caps()).isEmpty();
  }

  @Test
  void onlyConfiguredWeightsCount() {
    Methodology.Params p = Methodology.Params.parse(MethodologyTest.BASE.replace(ScoringDb.ECI,
        ScoringDb.ECI.replaceFirst("\\{\"EVIDENCE_COVERAGE\".*?}", "{\"RECENCY\":3,\"EVIDENCE_COVERAGE\":1}")));
    Eci.Result r = Eci.score(List.of(c(1, 1, true, 1, NOW.minusDays(500)), c(1, 2, true, 1, NOW)), 2, p.eci("*"),
        NOW);
    // (3 x 1.0 + 1 x 0.5) / 4
    assertThat(r.eci()).hasToString("87.50");
  }

  @Test
  void unresolvedAttributionCapsAtItsThreshold() {
    // 0.75 averages exactly; 0.7 does not in binary floating point.
    EciPolicy p = Methodology.Params.parse(MethodologyTest.BASE.replace("\"minAttribution\":0.7,\"attributionCap\"",
        "\"minAttribution\":0.75,\"attributionCap\"")).eci("*");
    assertThat(Eci.score(full(0.75, NOW), 2, p, NOW).caps()).isEmpty();
    Eci.Result r = Eci.score(full(0.74, NOW), 2, p, NOW);
    assertThat(r.eci()).hasToString("50.00");
    assertThat(r.caps()).containsOnly(entry(ATTRIBUTION_RELIABILITY,
        "UNRESOLVED_ATTRIBUTION"));
  }

  @Test
  void limitedCorroborationCapsBelowMinSources() {
    assertThat(eci(List.of(c(1, 1, true, 1, NOW), c(2, 2, true, 1, NOW))).caps()).isEmpty();
    Eci.Result r = eci(List.of(c(1, 1, true, 1, NOW), c(2, 1, true, 1, NOW)));
    assertThat(r.eci()).hasToString("60.00");
    assertThat(r.caps()).containsOnly(entry(INDEPENDENT_CORROBORATION,
        "LIMITED_CORROBORATION"));
  }

  @Test
  void staleEvidenceCapsAfterStaleDays() {
    Eci.Result fresh = eci(full(1, NOW.minusDays(730)));
    assertThat(fresh.caps()).isEmpty();
    assertThat(fresh.eci()).hasToString("85.40");
    Eci.Result r = eci(full(1, NOW.minusDays(731)));
    assertThat(r.eci()).hasToString("40.00");
    assertThat(r.caps()).containsOnly(entry(RECENCY, "STALE_EVIDENCE"));
  }

  @Test
  void aCapNeverRaisesALowerEci() {
    Eci.Result r = Eci.score(List.of(c(1, 1, true, 0.1, NOW.minusDays(5000))), 9, P, NOW);
    assertThat(r.caps()).containsOnlyKeys(ATTRIBUTION_RELIABILITY, INDEPENDENT_CORROBORATION, RECENCY);
    // (1/9 + 0.1 + 1/3 + 0 + 1) / 5
    assertThat(r.eci()).hasToString("30.89");
  }

  @Test
  void recencyIsClampedToZeroAndOne() {
    assertThat(eci(full(1, NOW.minusDays(5000))).observed().get(RECENCY)).isZero();
    assertThat(eci(full(1, NOW.plusDays(10))).observed().get(RECENCY)).isEqualTo(1.0);
  }

  /** Mandatory failure first: perfect other dimensions cannot rescue it, and no later cap is reported. */
  @Test
  void mandatoryValidationFailureWinsOverEverything() {
    List<Contribution> half = List.of(c(1, 1, true, 1, NOW), c(2, 2, false, 1, NOW));
    assertThat(eci(half).caps()).isEmpty();
    Eci.Result r = eci(List.of(c(1, 1, true, 0.1, NOW.minusDays(5000)), c(2, 1, false, 0.1, NOW),
        c(2, 1, false, 0.1, NOW)));
    assertThat(r.eci()).hasToString("0.00");
    assertThat(r.caps()).containsOnly(entry(VALIDATION_QUALITY,
        "MANDATORY_VALIDATION_FAILED"));
    assertThat(r.observed()).hasSize(5);
  }
}
