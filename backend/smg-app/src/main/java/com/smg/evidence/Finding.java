package com.smg.evidence;

import static tools.jackson.databind.DeserializationFeature.ACCEPT_FLOAT_AS_INT;
import static tools.jackson.databind.DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES;
import static tools.jackson.databind.DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES;
import static tools.jackson.databind.DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES;
import static tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS;
import static tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES;

import java.util.stream.Stream;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI finding contract (DRD §7.5): source version and new-file line span, contributor and contribution type, technology,
 * competency in a taxonomy version, claim type, demonstrable action, complexity rationale, deterministic corroboration,
 * confidence and limitations. Parsed strictly: an unknown, missing or null field fails.
 */
public record Finding(long objectVersionId, String path, int lineFrom, int lineTo, long developerId,
    String contributionType, String technology, long competencyId, long taxonomyVersionId, String claimType,
    String action, String complexityRationale, String corroboration, double confidence, String limitations) {

  static final JsonMapper STRICT = JsonMapper.builder()
      .enable(FAIL_ON_UNKNOWN_PROPERTIES, FAIL_ON_MISSING_CREATOR_PROPERTIES, FAIL_ON_NULL_CREATOR_PROPERTIES,
          FAIL_ON_NULL_FOR_PRIMITIVES, FAIL_ON_TRAILING_TOKENS)
      .disable(ACCEPT_FLOAT_AS_INT).build();

  public Finding {
    if (Stream.of(path, contributionType, technology, claimType, action, complexityRationale, corroboration)
        .anyMatch(String::isBlank) || lineFrom < 1 || lineTo < lineFrom || confidence < 0 || confidence > 1) {
      throw new IllegalArgumentException("finding violates the contract");
    }
  }

  /** One finding; throws {@link JacksonException} when it breaks the contract. */
  static Finding of(JsonNode node) {
    return STRICT.treeToValue(node, Finding.class);
  }

  /** The array of a {@code {"findings":[...]}} reply, or null when the reply is not exactly that envelope. */
  static JsonNode findings(String content) {
    try {
      JsonNode root = STRICT.readTree(content);
      JsonNode list = root.path("findings");
      return root.size() == 1 && list.isArray() ? list : null;
    } catch (JacksonException e) {
      return null;
    }
  }
}
