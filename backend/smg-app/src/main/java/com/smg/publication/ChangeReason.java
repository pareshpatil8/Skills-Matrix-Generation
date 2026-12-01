package com.smg.publication;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * Deterministic reason for a canonical score replacement (DRD §8.3, invariant 6). First match wins:
 * <ol>
 * <li>METHODOLOGY_CHANGE: the methodology version differs.</li>
 * <li>SCOPE_CHANGE: the scope key differs.</li>
 * <li>EVIDENCE_CORRECTION: an added observation supersedes another, or a dropped one has been superseded.</li>
 * <li>LATE_SONAR_FINDING / HISTORICAL_BACKFILL: an added observation's source event predates the previous source
 * watermark (Sonar source: late finding; otherwise backfill, PR-F028).</li>
 * <li>RECENCY_CONFIDENCE_ONLY: nothing was added; only time (decay, window, ECI) moved the result.</li>
 * <li>NEW_DEMONSTRATION: otherwise.</li>
 * </ol>
 * Correction comes before backfill because a correcting observation re-reads an old source event.
 */
interface ChangeReason {
  /** One observation behind a score: whether it supersedes / is superseded, its source event time and system. */
  record Obs(boolean supersedes, boolean superseded, OffsetDateTime time, boolean sonar) {
  }

  /** A score's methodology, scope key and observations by id. */
  record Side(long methodologyId, String scopeKey, Map<Long, Obs> observations) {
  }

  static String of(Side from, Side to, OffsetDateTime sourceWatermark) {
    if (from.methodologyId() != to.methodologyId()) {
      return "METHODOLOGY_CHANGE";
    }
    if (!from.scopeKey().equals(to.scopeKey())) {
      return "SCOPE_CHANGE";
    }
    List<Obs> added = to.observations().entrySet().stream()
        .filter(e -> !from.observations().containsKey(e.getKey())).map(Map.Entry::getValue).toList();
    boolean dropSuperseded = from.observations().entrySet().stream()
        .anyMatch(e -> !to.observations().containsKey(e.getKey()) && e.getValue().superseded());
    if (dropSuperseded || added.stream().anyMatch(Obs::supersedes)) {
      return "EVIDENCE_CORRECTION";
    }
    List<Obs> late = added.stream().filter(o -> o.time().isBefore(sourceWatermark)).toList();
    if (late.stream().anyMatch(Obs::sonar)) {
      return "LATE_SONAR_FINDING";
    }
    if (!late.isEmpty()) {
      return "HISTORICAL_BACKFILL";
    }
    return added.isEmpty() ? "RECENCY_CONFIDENCE_ONLY" : "NEW_DEMONSTRATION";
  }
}
