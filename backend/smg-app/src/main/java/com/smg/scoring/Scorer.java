package com.smg.scoring;

import com.smg.scoring.Methodology.Dimension;
import com.smg.scoring.Methodology.Gate;
import com.smg.scoring.Methodology.Params;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Deterministic sufficiency gate and proficiency for one (developer, competency) under one methodology (DRD §8.3). */
interface Scorer {
  JsonMapper JSON = JsonMapper.builder().build();

  /** One mapped contribution: base value (rule weight x attribution), source version, event time and outcome. */
  record Contribution(long id, String claimType, Dimension dimension, double value, long indicatorId, long sourceId,
      boolean verified, double attribution, OffsetDateTime time) {
  }

  /** proficiency is null unless the gate was met; never 0 for missing evidence. */
  record Result(boolean met, BigDecimal proficiency, String state, String sufficiencyJson, String scoreJson) {
  }

  static Result score(List<Contribution> cs, int totalIndicators, String technology, Params p) {
    Gate gate = p.gate(technology);
    // Repeated evidence of one contribution type decays geometrically; each type and dimension is credited apart.
    Map<Dimension, Double> raw = new EnumMap<>(Dimension.class);
    cs.stream().collect(Collectors.groupingBy(c -> c.dimension() + "|" + c.claimType())).values().forEach(group -> {
      List<Double> values = group.stream().map(c -> c.verified() ? c.value() : c.value() * p.partialFactor())
          .sorted(Comparator.reverseOrder()).toList();
      double credit = 0;
      double factor = 1;
      for (double v : values) {
        credit += v * factor;
        factor *= p.decay();
      }
      raw.merge(group.get(0).dimension(), credit, Double::sum);
    });
    double depth = raw.values().stream().mapToDouble(x -> x).sum();
    long indicators = cs.stream().mapToLong(Contribution::indicatorId).distinct().count();
    double attribution = cs.stream().mapToDouble(Contribution::attribution).average().orElseThrow();
    long sources = cs.stream().mapToLong(Contribution::sourceId).distinct().count();
    long verified = cs.stream().filter(Contribution::verified).count();
    double verifiedShare = (double) verified / cs.size();
    boolean strong = cs.stream().anyMatch(c -> c.verified() && c.value() >= gate.strongValue());
    List<String> failed = new ArrayList<>();
    check(failed, "COVERAGE", indicators >= gate.minIndicators());
    check(failed, "DEPTH", depth >= gate.minDepth());
    check(failed, "ATTRIBUTION", attribution >= gate.minAttribution());
    check(failed, "CORROBORATION", sources >= gate.minSources());
    check(failed, "EVIDENCE_QUALITY", verifiedShare >= gate.minVerifiedShare());
    boolean met = strong || failed.isEmpty();
    ObjectNode sufficiency = JSON.createObjectNode().put("met", met).put("strongSingle", strong)
        .put("indicators", indicators).put("depth", depth).put("attribution", attribution).put("sources", sources)
        .put("verifiedShare", verifiedShare);
    sufficiency.putPOJO("failed", failed);
    ObjectNode score = JSON.createObjectNode().put("experimental", p.experimental()).put("technology", technology);
    score.putPOJO("contributions", cs.stream().map(Contribution::id).toList());
    if (!met) {
      score.put("reason", "INSUFFICIENT_EVIDENCE").putPOJO("failed", failed);
      return new Result(false, null, "INSUFFICIENT", sufficiency.toString(), score.toString());
    }
    Map<Dimension, Double> weights = p.weights(technology);
    Map<Dimension, Double> dims = new EnumMap<>(Dimension.class);
    for (Dimension d : Dimension.values()) {
      dims.put(d, Math.min(10, raw.getOrDefault(d, 0.0) * p.pointsPerUnit()));
    }
    dims.put(Dimension.BREADTH, 10.0 * indicators / totalIndicators);
    double weighted = 0;
    double total = 0;
    for (Map.Entry<Dimension, Double> w : weights.entrySet()) {
      weighted += w.getValue() * dims.get(w.getKey());
      total += w.getValue();
    }
    BigDecimal proficiency = BigDecimal.valueOf(weighted / total).setScale(2, RoundingMode.HALF_UP);
    score.putPOJO("dimensions", dims).putPOJO("weights", weights);
    return new Result(true, proficiency, verified == cs.size() ? "VERIFIED" : "PARTIAL", sufficiency.toString(),
        score.toString());
  }

  /** No contribution left in scope (evidence aged out, corrected away): INSUFFICIENT, never a proficiency of 0. */
  static Result none(String technology, Params p) {
    ObjectNode score = JSON.createObjectNode().put("experimental", p.experimental()).put("technology", technology)
        .put("reason", "NO_EVIDENCE");
    score.putPOJO("contributions", List.of());
    return new Result(false, null, "INSUFFICIENT", "{\"met\":false,\"failed\":[\"NO_EVIDENCE\"]}", score.toString());
  }

  private static void check(List<String> failed, String name, boolean ok) {
    if (!ok) {
      failed.add(name);
    }
  }
}
