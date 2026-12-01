package com.smg.ai;

import com.smg.ai.QwenException.Kind;
import com.smg.ai.QwenService.Message;
import java.util.List;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The triage prompt and its strict parser, shared by the primary path, the fallback and the benchmark. */
final class Triage {
  static final String SYSTEM = "You triage one GitLab change for a developer competency review. Reply with JSON only: "
      + "{\"verdict\":\"SKIP\"} or {\"verdict\":\"LOW_VALUE\"} or {\"verdict\":\"ANALYSE_WITH_PRIMARY\"}. "
      + "SKIP: generated, vendored or lock files, formatting-only, merge or revert commits. "
      + "LOW_VALUE: trivial edits (typos, comments, renames, version bumps) that show no skill. "
      + "ANALYSE_WITH_PRIMARY: real logic, design, tests, security or data changes.";

  private static final JsonMapper JSON = JsonMapper.builder().build();

  static List<Message> prompt(String item) {
    return List.of(new Message("system", SYSTEM), new Message("user", item));
  }

  /** Exactly one of the three verdicts in a "verdict" field; anything else, including extra claims, is ignored or rejected. */
  static TriageVerdict parse(String content) {
    try {
      JsonNode verdict = JSON.readTree(content).path("verdict");
      return TriageVerdict.valueOf(verdict.asString());
    } catch (JacksonException | IllegalArgumentException e) {
      throw new QwenException(Kind.INVALID_RESPONSE, 200);
    }
  }
}
