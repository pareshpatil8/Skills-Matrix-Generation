package com.smg.publication;

import static org.assertj.core.api.Assertions.assertThat;

import com.smg.publication.ChangeReason.Obs;
import com.smg.publication.ChangeReason.Side;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Each reason rule and the order in which they apply (invariant 6). */
class ChangeReasonTest {
  static final OffsetDateTime MARK = OffsetDateTime.of(2026, 5, 1, 0, 0, 0, 0, ZoneOffset.UTC);
  static final Obs OLD = new Obs(false, false, MARK.minusDays(10), false);
  static final Obs NEW = new Obs(false, false, MARK, false); // at the watermark: not older, so not late
  static final Obs LATE = new Obs(false, false, MARK.minusNanos(1000), false);
  static final Obs LATE_SONAR = new Obs(false, false, MARK.minusDays(1), true);
  static final Obs NEW_SONAR = new Obs(false, false, MARK.plusDays(1), true);
  static final Obs CORRECTION = new Obs(true, false, MARK.minusDays(10), false);
  static final Obs SUPERSEDED = new Obs(false, true, MARK.minusDays(10), false);

  static Side side(long methodology, String scope, Map<Long, Obs> obs) {
    return new Side(methodology, scope, obs);
  }

  static String reason(Map<Long, Obs> from, Map<Long, Obs> to) {
    return ChangeReason.of(side(1, "k", from), side(1, "k", to), MARK);
  }

  @Test
  void methodologyThenScopeComeFirst() {
    Map<Long, Obs> late = Map.of(1L, LATE);
    assertThat(ChangeReason.of(side(1, "k", Map.of()), side(2, "j", late), MARK)).isEqualTo("METHODOLOGY_CHANGE");
    assertThat(ChangeReason.of(side(1, "k", Map.of()), side(1, "j", late), MARK)).isEqualTo("SCOPE_CHANGE");
  }

  @Test
  void anAddedCorrectionOrADroppedSupersededObservationIsACorrection() {
    assertThat(reason(Map.of(1L, OLD), Map.of(1L, OLD, 2L, CORRECTION))).isEqualTo("EVIDENCE_CORRECTION");
    assertThat(reason(Map.of(1L, OLD, 2L, SUPERSEDED), Map.of(1L, OLD))).isEqualTo("EVIDENCE_CORRECTION");
    assertThat(reason(Map.of(1L, OLD, 2L, LATE), Map.of(1L, OLD, 3L, CORRECTION))).isEqualTo("EVIDENCE_CORRECTION");
  }

  /** A kept correction or a kept superseded flag is not a new correction; a dropped plain one is recency. */
  @Test
  void keptOrPlainDroppedObservationsAreNotCorrections() {
    assertThat(reason(Map.of(1L, CORRECTION), Map.of(1L, CORRECTION))).isEqualTo("RECENCY_CONFIDENCE_ONLY");
    assertThat(reason(Map.of(1L, SUPERSEDED), Map.of(1L, SUPERSEDED))).isEqualTo("RECENCY_CONFIDENCE_ONLY");
    assertThat(reason(Map.of(1L, OLD, 2L, CORRECTION), Map.of(1L, OLD))).isEqualTo("RECENCY_CONFIDENCE_ONLY");
  }

  @Test
  void addedEvidenceOlderThanTheWatermarkIsBackfillOrALateSonarFinding() {
    assertThat(reason(Map.of(1L, OLD), Map.of(1L, OLD, 2L, LATE))).isEqualTo("HISTORICAL_BACKFILL");
    assertThat(reason(Map.of(1L, OLD), Map.of(1L, OLD, 2L, LATE, 3L, LATE_SONAR))).isEqualTo("LATE_SONAR_FINDING");
    assertThat(reason(Map.of(1L, OLD), Map.of(1L, OLD, 2L, LATE, 3L, NEW_SONAR))).isEqualTo("HISTORICAL_BACKFILL");
  }

  @Test
  void newerEvidenceIsANewDemonstrationAndNoAddedEvidenceIsRecency() {
    assertThat(reason(Map.of(1L, OLD), Map.of(1L, OLD, 2L, NEW))).isEqualTo("NEW_DEMONSTRATION");
    assertThat(reason(Map.of(), Map.of(2L, NEW_SONAR))).isEqualTo("NEW_DEMONSTRATION");
    assertThat(reason(Map.of(1L, OLD), Map.of(1L, OLD))).isEqualTo("RECENCY_CONFIDENCE_ONLY");
    assertThat(reason(Map.of(), Map.of())).isEqualTo("RECENCY_CONFIDENCE_ONLY");
  }
}
