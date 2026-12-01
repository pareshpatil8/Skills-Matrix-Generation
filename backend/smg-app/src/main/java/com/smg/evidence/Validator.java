package com.smg.evidence;

import static com.smg.ingest.gitlab.GitLabCollector.digest;

import com.smg.evidence.AttributionCheck.Link;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Validator pipeline in DRD §7.5 order: schema, taxonomy, span, attribution, deterministic cross-check with the typed
 * claim validator, sufficiency, then duplicate and contradiction. The first failing step decides; only an accepted
 * finding becomes an observation.
 */
final class Validator {
  static final String VERSION = "1.1.0";

  /** The versions an observation is valid under; equal versions and input reuse the same observation. */
  record Versions(long modelConfigId, String promptVersion, String validatorVersion) {}

  sealed interface Verdict {}

  record Accept(Finding finding, String fingerprint, Link link) implements Verdict {}

  record Reuse(long observationId) implements Verdict {}

  /** findingJson holds contract fields only ("{}" when the finding did not parse). */
  record Reject(String outcome, String reason, String findingJson) implements Verdict {}

  private final AttributionCheck attribution;
  private final List<Check> steps;
  private final ConflictCheck contradiction;
  private final Evidence evidence;

  Validator(JdbcClient jdbc, Evidence evidence) {
    this.attribution = new AttributionCheck(jdbc);
    this.steps = List.of(new TaxonomyCheck(jdbc), new SpanCheck(), attribution, new CorroborationCheck(),
        new SufficiencyCheck());
    this.contradiction = new ConflictCheck(jdbc);
    this.evidence = evidence;
  }

  Verdict validate(JsonNode node, Part part, Versions versions) {
    Finding f;
    try {
      f = Finding.of(node);
    } catch (JacksonException e) {
      return new Reject("QUARANTINED", "SCHEMA_INVALID", "{}");
    }
    String json = Finding.STRICT.writeValueAsString(f);
    for (Check step : steps) {
      String reason = step.check(f, part);
      if (reason != null) {
        return new Reject(reason.equals("CLAIM_TYPE_UNKNOWN") ? "UNVERIFIABLE" : "QUARANTINED", reason, json);
      }
    }
    String fingerprint = digest("SHA-256", String.join("\u0000", part.inputFingerprint(), f.claimType(), f.path(),
        f.lineFrom() + "-" + f.lineTo(), Long.toString(f.developerId())));
    Optional<Long> same = evidence.existing(fingerprint, part.extractorVersion(), versions);
    if (same.isPresent()) {
      return new Reuse(same.get());
    }
    String conflict = contradiction.check(f, part);
    if (conflict != null) {
      return new Reject("CONTRADICTED", conflict, json);
    }
    return new Accept(f, fingerprint, attribution.link(f, part).orElseThrow());
  }
}
