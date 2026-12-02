package com.smg.evidence;

import static com.smg.ingest.gitlab.GitLabCollector.digest;

import com.smg.evidence.Validator.Accept;
import com.smg.evidence.Validator.Reject;
import com.smg.evidence.Validator.Versions;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Observation-layer writes, one transaction per finding (data-model invariant 4), and the accepted-observation query.
 * Rows are never updated: a correction appends an observation that supersedes the current one of the same input.
 */
@Component
public class Evidence {
  /**
   * Claim types a typed validator can verify or a deterministic Sonar rule derives; only these may map to an indicator
   * (DRD §8.2: imports never map).
   */
  public static final Set<String> CLAIM_TYPES = Stream.concat(ClaimValidators.REGISTRY.keySet().stream(),
      SonarEvidence.CLAIM_TYPES.stream()).collect(Collectors.toUnmodifiableSet());
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;

  Evidence(JdbcClient jdbc, PlatformTransactionManager txManager) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txManager);
  }

  /** Current accepted observations attributed to a developer (superseded ones and quarantine excluded). */
  public List<Long> accepted(long developerId) {
    return jdbc.sql("SELECT o.id FROM technical_observation o JOIN observation_attribution a ON a.observation_id = o.id "
        + "WHERE a.developer_id = ? AND NOT EXISTS (SELECT 1 FROM technical_observation n WHERE n.supersedes_id = o.id) "
        + "ORDER BY o.id").param(developerId).query(Long.class).list();
  }

  /** The observation already accepted for this input under the same versions. */
  Optional<Long> existing(String fingerprint, String extractorVersion, Versions v) {
    return jdbc.sql("SELECT id FROM technical_observation WHERE input_fingerprint = ? AND extractor_version = ? "
        + "AND model_config_id = ? AND validator_version = ?")
        .params(fingerprint, extractorVersion, v.modelConfigId(), v.validatorVersion()).query(Long.class).optional();
  }

  /** Observation, evidence reference, attribution and VERIFIED validation: all or nothing. */
  long accept(Part p, Accept a, Versions v) {
    Finding f = a.finding();
    String facts = JSON.createObjectNode().put("contributionType", f.contributionType())
        .put("technology", f.technology()).put("action", f.action())
        .put("complexityRationale", f.complexityRationale()).put("corroboration", f.corroboration())
        .put("confidence", f.confidence()).put("limitations", f.limitations()).toString();
    return tx.execute(s -> {
      Long supersedes = jdbc.sql("SELECT id FROM technical_observation o WHERE input_fingerprint = ? AND NOT EXISTS "
          + "(SELECT 1 FROM technical_observation n WHERE n.supersedes_id = o.id)").param(a.fingerprint())
          .query(Long.class).optional().orElse(null);
      long id = insert("INSERT INTO technical_observation (object_version_id, claim_type, facts_json, extractor_version, "
          + "model_config_id, prompt_version, validator_version, input_fingerprint, supersedes_id) "
          + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", p.versionId(), f.claimType(), facts, p.extractorVersion(),
          v.modelConfigId(), v.promptVersion(), v.validatorVersion(), a.fingerprint(), supersedes);
      insert("INSERT INTO evidence_reference (observation_id, source_system, project_ref, object_external_id, revision, "
          + "path, line_from, line_to) VALUES (?, 'GITLAB', ?, ?, ?, ?, ?, ?)", id, p.projectRef(), p.externalId(),
          p.revision(), f.path(), f.lineFrom(), f.lineTo());
      insert("INSERT INTO observation_attribution (observation_id, developer_id, contribution_link_id, confidence) "
          + "VALUES (?, ?, ?, ?)", id, f.developerId(), a.link().id(), a.link().confidence());
      insert("INSERT INTO claim_validation (observation_id, outcome, reason_codes_json, validator_version) "
          + "VALUES (?, 'VERIFIED', '[]', ?)", id, v.validatorVersion());
      return id;
    });
  }

  /**
   * Quarantined finding and its validation outcome: all or nothing. The same finding of the same attempt is stored once
   * (uq_quarantine_finding); asking again returns the stored row.
   */
  long quarantine(long attemptId, Reject r, String validatorVersion) {
    String fingerprint = digest("SHA-256", r.reason() + "\u0000" + r.findingJson());
    return tx.execute(s -> {
      Optional<Long> same = jdbc.sql("SELECT id FROM quarantined_finding WHERE attempt_id = ? AND finding_fingerprint = ?")
          .params(attemptId, fingerprint).query(Long.class).optional();
      if (same.isPresent()) {
        return same.get();
      }
      long id = insert("INSERT INTO quarantined_finding (attempt_id, reason, finding_json, finding_fingerprint) "
          + "VALUES (?, ?, ?, ?)", attemptId, r.reason(), r.findingJson(), fingerprint);
      insert("INSERT INTO claim_validation (quarantined_id, outcome, reason_codes_json, validator_version) "
          + "VALUES (?, ?, ?, ?)", id, r.outcome(), "[\"" + r.reason() + "\"]", validatorVersion);
      return id;
    });
  }

  private long insert(String sql, Object... params) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql(sql).params(params).update(key, "id");
    return key.getKey().longValue();
  }
}
