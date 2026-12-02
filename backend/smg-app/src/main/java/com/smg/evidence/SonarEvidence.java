package com.smg.evidence;

import static com.smg.ingest.gitlab.GitLabCollector.digest;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deterministic observations from Sonar evidence (PR-F010, PR-F021, CR-05, DRD §6.2, §39): rule-derived, no Qwen call.
 * A security, reliability or maintainability issue resolved FIXED is credited only with linked remediation evidence:
 * the analysis dated at the issue's closeDate exposes a revision, that commit belongs to exactly one merged merge
 * request of the linked GitLab project, and that MR has a credited, unambiguous AUTHOR link (its GitLab confidence).
 * The issue's author (SCM blame, the introducer) is never credited. A missing link yields no observation and a
 * FIX_ATTRIBUTION limitation of the project. One observation per issue (input fingerprint), so re-running adds nothing
 * (PR-F014). SonarQube reports coverage per project only: per-developer coverage is a DEVELOPER_COVERAGE limitation.
 */
@Component
public class SonarEvidence {
  static final String VERSION = "sonar-rules-1";
  static final Set<String> CLAIM_TYPES = Set.of("SONAR_SECURITY_FIX", "SONAR_RELIABILITY_FIX",
      "SONAR_MAINTAINABILITY_FIX");
  static final String NO_DEVELOPER_COVERAGE = "SonarQube reports coverage per project only; per-developer coverage "
      + "is not supported (CR-05)";
  static final String NO_FIX_ATTRIBUTION = "fixed issues without linked remediation evidence: ";
  /** Legacy issue type to software quality; newer servers also send impacts[].softwareQuality. */
  private static final Map<String, String> QUALITY = Map.of("VULNERABILITY", "SECURITY", "BUG", "RELIABILITY",
      "CODE_SMELL", "MAINTAINABILITY");
  private static final Pattern SHA = Pattern.compile("[0-9a-f]{40,64}");
  private static final DateTimeFormatter SONAR_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ");
  private static final JsonMapper JSON = JsonMapper.builder().build();
  // A revision's payload never changes, so each issue revision is classified once (T46: no CLOB scan per pass).
  // Payloads are compact Jackson output, so the resolution filter is exact; an open issue has no resolution.
  private static final String SCAN = "INSERT INTO sonar_issue_scan (version_id, fixed) SELECT v.id, "
      + "CASE WHEN v.payload_json LIKE '%\"resolution\":\"FIXED\"%' THEN 1 ELSE 0 END FROM source_object_version v "
      + "JOIN source_object o ON o.id = v.source_object_id WHERE o.object_type = 'SONAR_ISSUE' "
      + "AND NOT EXISTS (SELECT 1 FROM sonar_issue_scan s WHERE s.version_id = v.id)";
  private static final String CANDIDATES = "SELECT v.id AS version_id, o.id AS issue_id, v.payload_json AS payload, "
      + "l.id AS link_id, l.project_id, l.endpoint_id, l.sonar_project_key AS project_key "
      + "FROM sonar_issue_scan s JOIN source_object_version v ON v.id = s.version_id "
      + "JOIN source_object o ON o.id = v.source_object_id JOIN sonar_project_link l ON l.id = o.sonar_project_link_id "
      + "WHERE s.fixed = 1 "
      + "AND NOT EXISTS (SELECT 1 FROM technical_observation t WHERE t.object_version_id = v.id "
      + "AND t.extractor_version = '" + VERSION + "') ORDER BY v.id";

  private record Candidate(long versionId, long issueId, String payload, long linkId, long projectId, long endpointId,
      String projectKey) {}

  private record Project(long endpointId, String projectKey) {}

  private record Author(long linkId, BigDecimal confidence, long developerId) {}

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;

  public SonarEvidence(JdbcClient jdbc, PlatformTransactionManager txManager) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txManager);
  }

  /** Observes every fixed issue not yet observed, one transaction each, then records the limitations. */
  public int observe() {
    jdbc.sql("INSERT INTO sonar_coverage (endpoint_id, project_key, evidence, status, note, object_count) "
        + "SELECT DISTINCT c.endpoint_id, c.project_key, 'DEVELOPER_COVERAGE', 'UNAVAILABLE', ?, 0 "
        + "FROM sonar_coverage c WHERE NOT EXISTS (SELECT 1 FROM sonar_coverage x WHERE x.endpoint_id = c.endpoint_id "
        + "AND x.project_key = c.project_key AND x.evidence = 'DEVELOPER_COVERAGE')").param(NO_DEVELOPER_COVERAGE)
        .update();
    scan();
    long config = config();
    Map<Project, Map<Long, String>> gaps = new LinkedHashMap<>(); // per project: unattributed issue -> reason
    int written = 0;
    for (Candidate c : jdbc.sql(CANDIDATES).query(Candidate.class).list()) {
      String gap;
      try {
        gap = tx.execute(s -> observe(c, config));
      } catch (DuplicateKeyException e) {
        gap = null; // a concurrent extraction observed this issue first
      }
      Map<Long, String> issues = gaps.computeIfAbsent(new Project(c.endpointId(), c.projectKey()), k -> new TreeMap<>());
      if ("".equals(gap)) {
        written++;
        issues.remove(c.issueId()); // an earlier revision of the issue may have lacked the link
      } else if (gap != null) {
        issues.put(c.issueId(), gap);
      }
    }
    gaps.forEach(this::limitation);
    return written;
  }

  private void scan() {
    try {
      jdbc.sql(SCAN).update();
    } catch (DuplicateKeyException e) {
      scan(); // a concurrent pass classified some revisions first: classify the rest
    }
  }

  /** "" when observed, null when nothing is to be credited, otherwise why the fix is not attributable. */
  private String observe(Candidate c, long config) {
    JsonNode issue = JSON.readTree(c.payload()).path("issue");
    String quality = QUALITY.getOrDefault(text(issue, "type"),
        text(issue.path("impacts").path(0), "softwareQuality"));
    String claimType = "SONAR_" + quality + "_FIX";
    String key = text(issue, "key");
    String fingerprint = digest("SHA-256", VERSION + "\u0000" + key);
    if (!CLAIM_TYPES.contains(claimType) || jdbc.sql("SELECT COUNT(*) FROM technical_observation "
        + "WHERE input_fingerprint = ?").param(fingerprint).query(Long.class).single() > 0) {
      return null;
    }
    Optional<String> analysis = closingAnalysis(c.linkId(), text(issue, "closeDate"));
    if (analysis.isEmpty()) {
      return "NO_ANALYSIS";
    }
    String sha = text(JSON.readTree(analysis.get()), "revision"); // absent where the server does not expose it
    if (!SHA.matcher(sha).matches()) {
      return "NO_REVISION";
    }
    List<Long> mergeRequests = jdbc.sql("SELECT v.id, v.payload_json FROM source_object_version v "
        + "JOIN source_object o ON o.id = v.source_object_id WHERE o.project_id = ? AND o.object_type = 'MERGE_REQUEST' "
        + "AND v.revision = (SELECT MAX(x.revision) FROM source_object_version x WHERE x.source_object_id = o.id) "
        + "AND v.payload_json LIKE ? ORDER BY v.id").params(c.projectId(), "%\"" + sha + "\"%")
        .query((rs, n) -> remediates(rs.getString(2), sha) ? rs.getLong(1) : null).list().stream()
        .filter(Objects::nonNull).toList();
    if (mergeRequests.size() != 1) {
      return mergeRequests.isEmpty() ? "NO_MERGE_REQUEST" : "AMBIGUOUS_MERGE_REQUEST";
    }
    List<Author> authors = jdbc.sql("SELECT l.id AS link_id, l.confidence, COALESCE(d.merged_into_id, d.id) "
        + "AS developer_id FROM contribution_link l LEFT JOIN developer_alias a ON a.verified_key = l.actor_key "
        + "JOIN developer d ON d.id = COALESCE(l.developer_id, a.developer_id) WHERE l.object_version_id = ? "
        + "AND l.role = 'AUTHOR' AND l.ambiguity_reason IS NULL ORDER BY l.confidence DESC, l.id")
        .param(mergeRequests.get(0)).query(Author.class).list();
    if (authors.isEmpty()) {
      return "UNATTRIBUTED";
    }
    if (authors.stream().map(Author::developerId).distinct().count() > 1) {
      return "AMBIGUOUS_AUTHOR"; // e.g. a squash MR carrying several commit authors (DRD: ambiguous is unattributed)
    }
    Author a = authors.get(0);
    if (jdbc.sql("SELECT COUNT(*) FROM contribution_link l JOIN developer_alias s ON s.verified_key = l.actor_key "
        + "JOIN developer d ON d.id = s.developer_id WHERE l.object_version_id = ? AND l.role = 'SONAR_AUTHOR' "
        + "AND COALESCE(d.merged_into_id, d.id) = ?").params(c.versionId(), a.developerId()).query(Long.class)
        .single() > 0) {
      return "AUTHOR_INTRODUCED"; // never credit a developer for an issue they introduced
    }
    String rule = text(issue, "rule");
    String facts = JSON.createObjectNode().put("technology", "sonar:" + rule.split(":")[0]).put("rule", rule)
        .put("issue", key).put("quality", quality).put("revision", sha).toString();
    KeyHolder id = new GeneratedKeyHolder();
    jdbc.sql("INSERT INTO technical_observation (object_version_id, claim_type, facts_json, extractor_version, "
        + "model_config_id, prompt_version, validator_version, input_fingerprint) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
        .params(c.versionId(), claimType, facts, VERSION, config, VERSION, VERSION, fingerprint).update(id, "id");
    long observation = id.getKey().longValue();
    jdbc.sql("INSERT INTO observation_attribution (observation_id, developer_id, contribution_link_id, confidence) "
        + "VALUES (?, ?, ?, ?)").params(observation, a.developerId(), a.linkId(), a.confidence()).update();
    jdbc.sql("INSERT INTO claim_validation (observation_id, outcome, reason_codes_json, validator_version) "
        + "VALUES (?, 'VERIFIED', '[]', ?)").params(observation, VERSION).update();
    return "";
  }

  /** Payload of the collected analysis dated at {@code closeDate}; empty when there is none or no valid date. */
  private Optional<String> closingAnalysis(long linkId, String closeDate) {
    try {
      return jdbc.sql("SELECT v.payload_json FROM source_object o JOIN source_object_version v "
          + "ON v.source_object_id = o.id WHERE o.sonar_project_link_id = ? AND o.object_type = 'SONAR_ANALYSIS' "
          + "AND v.event_time = ? ORDER BY v.id DESC FETCH FIRST 1 ROWS ONLY")
          .params(linkId, OffsetDateTime.parse(closeDate, SONAR_TIME)).query(String.class).optional();
    } catch (DateTimeParseException e) {
      return Optional.empty();
    }
  }

  /** The merged MR's merge or squash commit, or one of its commits, is the analysed revision. */
  private static boolean remediates(String payload, String sha) {
    JsonNode p = JSON.readTree(payload);
    JsonNode mr = p.path("merge_request");
    return "merged".equals(text(mr, "state")) && (sha.equals(text(mr, "merge_commit_sha"))
        || sha.equals(text(mr, "squash_commit_sha"))
        || StreamSupport.stream(p.path("commits").spliterator(), false).anyMatch(c -> sha.equals(text(c, "id"))));
  }

  /** FIX_ATTRIBUTION of a project seen this pass: UNAVAILABLE with reason counts, or AVAILABLE when all are linked. */
  private void limitation(Project p, Map<Long, String> issues) {
    Map<String, Long> reasons = issues.values().stream()
        .collect(Collectors.groupingBy(Function.identity(), TreeMap::new, Collectors.counting()));
    String status = issues.isEmpty() ? "AVAILABLE" : "UNAVAILABLE";
    String note = issues.isEmpty() ? null : NO_FIX_ATTRIBUTION + reasons;
    if (jdbc.sql("UPDATE sonar_coverage SET status = ?, note = ?, object_count = ?, collected_at = CURRENT_TIMESTAMP "
        + "WHERE endpoint_id = ? AND project_key = ? AND evidence = 'FIX_ATTRIBUTION'")
        .params(status, note, issues.size(), p.endpointId(), p.projectKey()).update() == 0) {
      jdbc.sql("INSERT INTO sonar_coverage (endpoint_id, project_key, evidence, status, note, object_count) "
          + "VALUES (?, ?, 'FIX_ATTRIBUTION', ?, ?, ?)").params(p.endpointId(), p.projectKey(), status, note,
              issues.size()).update();
    }
  }

  /** The model_config_version row standing for "no model": observation rows require one. */
  private long config() {
    try {
      jdbc.sql("INSERT INTO model_config_version (model_identifier, endpoint_ref, prompt_version, schema_version, "
          + "transport) VALUES ('deterministic', 'none', ?, ?, 'HTTPS')").params(VERSION, VERSION).update();
    } catch (DuplicateKeyException e) {
      // registered by an earlier run
    }
    return jdbc.sql("SELECT id FROM model_config_version WHERE model_identifier = 'deterministic' "
        + "AND prompt_version = ? AND schema_version = ?").params(VERSION, VERSION).query(Long.class).single();
  }

  private static String text(JsonNode node, String field) {
    JsonNode v = node.path(field);
    return v.isString() ? v.asString() : "";
  }
}
