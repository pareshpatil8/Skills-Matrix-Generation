package com.smg.scoring;

import static tools.jackson.databind.DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES;
import static tools.jackson.databind.DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES;
import static tools.jackson.databind.DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES;
import static tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS;
import static tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES;

import com.smg.evidence.Evidence;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/** A methodology version: taxonomy, mapping-rule version and its immutable, strictly parsed params_json. */
record Methodology(long id, long taxonomyVersionId, String mappingRuleVersion, Params params) {

  enum Dimension { IMPLEMENTATION_DEPTH, QUALITY, VERIFICATION, RESILIENCE_SECURITY, BREADTH }

  /** claimType + observation technology map to indicators ("COMPETENCY/INDICATOR") with a base weight. */
  record Rule(String claimType, String technology, Dimension dimension, double weight, List<String> indicators) {
    Rule {
      // Only validated claims are applied skill; an import or reference has no claim type, so it never maps.
      if (!Evidence.CLAIM_TYPES.contains(claimType) || dimension == Dimension.BREADTH || weight <= 0
          || indicators.isEmpty()) {
        throw new IllegalArgumentException("invalid mapping rule " + claimType);
      }
    }
  }

  /** Sufficiency thresholds (DRD §8.3); strongValue lets one substantial verified contribution qualify alone. */
  record Gate(int minIndicators, double minDepth, double minAttribution, int minSources, double minVerifiedShare,
      double strongValue) {
  }

  /** Gate and weights are keyed by technology code with "*" as the default. */
  record Params(boolean experimental, List<Rule> mapping, Map<String, Gate> sufficiency,
      Map<String, Map<Dimension, Double>> weights, double partialFactor, double decay, double pointsPerUnit) {
    Params {
      if (!sufficiency.containsKey("*") || !weights.containsKey("*") || weights.values().stream().anyMatch(w ->
          w.values().stream().anyMatch(x -> x < 0) || w.values().stream().mapToDouble(x -> x).sum() <= 0)
          || partialFactor < 0 || partialFactor > 1 || decay < 0 || decay >= 1 || pointsPerUnit <= 0) {
        throw new IllegalArgumentException("invalid methodology params");
      }
    }

    static Params parse(String json) {
      return STRICT.readValue(json, Params.class);
    }

    Optional<Rule> rule(String claimType, String technology) {
      return mapping.stream().filter(r -> r.claimType().equals(claimType) && r.technology().equals(technology))
          .findFirst();
    }

    Gate gate(String technology) {
      return sufficiency.getOrDefault(technology, sufficiency.get("*"));
    }

    Map<Dimension, Double> weights(String technology) {
      return weights.getOrDefault(technology, weights.get("*"));
    }
  }

  static final JsonMapper STRICT = JsonMapper.builder()
      .enable(FAIL_ON_UNKNOWN_PROPERTIES, FAIL_ON_MISSING_CREATOR_PROPERTIES, FAIL_ON_NULL_CREATOR_PROPERTIES,
          FAIL_ON_NULL_FOR_PRIMITIVES, FAIL_ON_TRAILING_TOKENS).build();

  static Methodology load(JdbcClient jdbc, long id) {
    return jdbc.sql("SELECT id, taxonomy_version_id, mapping_rule_version, params_json FROM methodology_version "
        + "WHERE id = ?").param(id)
        .query((rs, n) -> new Methodology(rs.getLong(1), rs.getLong(2), rs.getString(3), Params.parse(rs.getString(4))))
        .single();
  }
}
