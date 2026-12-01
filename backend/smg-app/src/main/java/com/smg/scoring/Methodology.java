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

  /** ECI dimensions, as seeded in eci_dimension (DRD §9). */
  enum EciDimension {
    EVIDENCE_COVERAGE, ATTRIBUTION_RELIABILITY, INDEPENDENT_CORROBORATION, RECENCY, VALIDATION_QUALITY
  }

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
    Gate {
      if (minIndicators < 1 || minDepth < 0 || !in(minAttribution, 1) || minSources < 1 || !in(minVerifiedShare, 1)
          || strongValue <= 0) {
        throw new IllegalArgumentException("invalid sufficiency gate");
      }
    }
  }

  /**
   * ECI policy (DRD §9.1): dimension weights; verified share below minVerifiedShare is a mandatory failure (ECI 0);
   * otherwise ECI is capped for attribution below minAttribution, fewer than minSources sources, or newest evidence
   * older than staleDays. Corroboration is full at targetSources; recency falls linearly to 0 at horizonDays.
   */
  record EciPolicy(Map<EciDimension, Double> weights, double minVerifiedShare, double minAttribution,
      double attributionCap, int minSources, int targetSources, double corroborationCap, int horizonDays,
      int staleDays, double recencyCap) {
    EciPolicy {
      if (invalid(weights) || !in(minVerifiedShare, 1) || !in(minAttribution, 1) || !in(attributionCap, 100)
          || !in(corroborationCap, 100) || !in(recencyCap, 100) || minSources < 1 || targetSources < 1
          || horizonDays < 1 || staleDays < 1) {
        throw new IllegalArgumentException("invalid ECI policy");
      }
    }
  }

  private static boolean in(double x, double max) {
    return x >= 0 && x <= max;
  }

  private static boolean invalid(Map<?, Double> weights) {
    return weights.values().stream().anyMatch(x -> x < 0) || weights.values().stream().mapToDouble(x -> x).sum() <= 0;
  }

  /** Gate, weights and ECI policy are keyed by technology code with "*" as the default. */
  record Params(boolean experimental, List<Rule> mapping, Map<String, Gate> sufficiency,
      Map<String, Map<Dimension, Double>> weights, double partialFactor, double decay, double pointsPerUnit,
      Map<String, EciPolicy> eci) {
    Params {
      if (!sufficiency.containsKey("*") || !weights.containsKey("*") || !eci.containsKey("*")
          || weights.values().stream().anyMatch(Methodology::invalid)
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

    EciPolicy eci(String technology) {
      return eci.getOrDefault(technology, eci.get("*"));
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
