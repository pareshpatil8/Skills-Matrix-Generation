package com.smg.extract;

import com.smg.extract.Extractor.Decision;
import com.smg.extract.Extractor.Outcome;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.EnumMap;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Eligibility statistics of one extraction run for the Qwen capacity model (CR-01, DRD §37.1). */
final class ExtractionStats {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final Map<Decision, Integer> decisions = new EnumMap<>(Decision.class);
  private final Map<String, Integer> skipReasons = new TreeMap<>();
  private long promptTokens;

  void add(Outcome o) {
    decisions.merge(o.decision(), 1, Integer::sum);
    o.skipReasons().forEach(r -> skipReasons.merge(r, 1, Integer::sum));
    promptTokens += o.promptTokens();
  }

  /** {"changeSets", per-decision counts, "eligibleFraction" (AI_ELIGIBLE / change sets), "estimatedPromptTokens", "skipReasons"}. */
  String json() {
    int total = decisions.values().stream().mapToInt(Integer::intValue).sum();
    int eligible = decisions.getOrDefault(Decision.AI_ELIGIBLE, 0);
    ObjectNode o = JSON.createObjectNode().put("changeSets", total);
    for (Decision d : Decision.values()) {
      o.put(d.name(), decisions.getOrDefault(d, 0));
    }
    o.put("eligibleFraction", total == 0 ? BigDecimal.ZERO
        : BigDecimal.valueOf(eligible).divide(BigDecimal.valueOf(total), 4, RoundingMode.HALF_UP));
    o.put("estimatedPromptTokens", promptTokens);
    o.set("skipReasons", JSON.valueToTree(skipReasons));
    return o.toString();
  }
}
