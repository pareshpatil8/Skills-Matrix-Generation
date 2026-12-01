package com.smg.scoring;

import com.smg.scoring.Methodology.EciDimension;
import com.smg.scoring.Methodology.EciPolicy;
import com.smg.scoring.Scorer.Contribution;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Evidence Confidence Index 0..100 for one (developer, competency), separate from proficiency (DRD §9). Only accepted
 * observations reach it. Recency lowers ECI only; proficiency never ages (DRD §9.2, AT-11).
 */
interface Eci {
  /** observed: normalized 0..1 value per dimension; caps: the cap or failure each dimension applied. */
  record Result(BigDecimal eci, Map<EciDimension, Double> observed, Map<EciDimension, String> caps) {
  }

  static Result score(List<Contribution> cs, int totalIndicators, EciPolicy p, OffsetDateTime asOf) {
    long indicators = cs.stream().mapToLong(Contribution::indicatorId).distinct().count();
    long sources = cs.stream().mapToLong(Contribution::sourceId).distinct().count();
    double attribution = cs.stream().mapToDouble(Contribution::attribution).average().orElseThrow();
    double verifiedShare = (double) cs.stream().filter(Contribution::verified).count() / cs.size();
    OffsetDateTime newest = cs.stream().map(Contribution::time).max(OffsetDateTime::compareTo).orElseThrow();
    long ageDays = Duration.between(newest, asOf).toDays();
    Map<EciDimension, Double> observed = new EnumMap<>(EciDimension.class);
    observed.put(EciDimension.EVIDENCE_COVERAGE, (double) indicators / totalIndicators);
    observed.put(EciDimension.ATTRIBUTION_RELIABILITY, attribution);
    observed.put(EciDimension.INDEPENDENT_CORROBORATION, Math.min(1, (double) sources / p.targetSources()));
    // Evidence stamped after asOf (clock skew) counts as current, never above 1.
    observed.put(EciDimension.RECENCY, Math.min(1, Math.max(0, 1 - (double) ageDays / p.horizonDays())));
    observed.put(EciDimension.VALIDATION_QUALITY, verifiedShare);
    Map<EciDimension, String> caps = new EnumMap<>(EciDimension.class);
    double eci = 0;
    if (verifiedShare < p.minVerifiedShare()) {
      // Mandatory validation failure first: good scores in other dimensions cannot rescue disallowed evidence.
      caps.put(EciDimension.VALIDATION_QUALITY, "MANDATORY_VALIDATION_FAILED");
    } else {
      double weighted = 0;
      double total = 0;
      for (Map.Entry<EciDimension, Double> w : p.weights().entrySet()) {
        weighted += w.getValue() * observed.get(w.getKey());
        total += w.getValue();
      }
      eci = 100 * weighted / total;
      eci = cap(eci, caps, attribution < p.minAttribution(), EciDimension.ATTRIBUTION_RELIABILITY, p.attributionCap(),
          "UNRESOLVED_ATTRIBUTION");
      eci = cap(eci, caps, sources < p.minSources(), EciDimension.INDEPENDENT_CORROBORATION, p.corroborationCap(),
          "LIMITED_CORROBORATION");
      eci = cap(eci, caps, ageDays > p.staleDays(), EciDimension.RECENCY, p.recencyCap(), "STALE_EVIDENCE");
    }
    return new Result(BigDecimal.valueOf(eci).setScale(2, RoundingMode.HALF_UP), observed, caps);
  }

  private static double cap(double eci, Map<EciDimension, String> caps, boolean applies, EciDimension d, double cap,
      String reason) {
    if (!applies) {
      return eci;
    }
    caps.put(d, reason);
    return Math.min(eci, cap);
  }
}
