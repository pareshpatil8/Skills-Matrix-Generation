package com.smg.scoring;

import com.zaxxer.hikari.HikariDataSource;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

/**
 * Fresh migrated H2 (MODE=Oracle): two GitLab projects, two developers, a model config and a RETIRED taxonomy with
 * competency C (technology JAVA, indicators A and B) and competency D (technology SQL, indicator X).
 */
final class ScoringDb implements AutoCloseable {
  /** Rules: PARAMETERIZED_SQL -> C/A + D/X, UNIT_TEST_ADDED -> C/B, KAFKA_MANUAL_COMMIT (weight 2) -> C/A. */
  static final String RULES = "[{\"claimType\":\"PARAMETERIZED_SQL\",\"technology\":\"language:java\","
      + "\"dimension\":\"RESILIENCE_SECURITY\",\"weight\":1,\"indicators\":[\"C/A\",\"D/X\"]},"
      + "{\"claimType\":\"UNIT_TEST_ADDED\",\"technology\":\"language:java\",\"dimension\":\"VERIFICATION\","
      + "\"weight\":1,\"indicators\":[\"C/B\"]},"
      + "{\"claimType\":\"KAFKA_MANUAL_COMMIT\",\"technology\":\"language:java\",\"dimension\":\"IMPLEMENTATION_DEPTH\","
      + "\"weight\":2,\"indicators\":[\"C/A\"]}]";
  static final String GATE = "{\"minIndicators\":2,\"minDepth\":1.5,\"minAttribution\":0.7,\"minSources\":2,"
      + "\"minVerifiedShare\":0.5,\"strongValue\":1.8}";
  static final String WEIGHTS = "{\"RESILIENCE_SECURITY\":0.25,\"VERIFICATION\":0.25,\"IMPLEMENTATION_DEPTH\":0.25,"
      + "\"BREADTH\":0.25}";

  /** Event time of every source() version: 31 days before ScoringTaskTest.T1. */
  static final OffsetDateTime EVENT_TIME = OffsetDateTime.of(2025, 12, 1, 0, 0, 0, 0, ZoneOffset.UTC);

  final HikariDataSource ds = new HikariDataSource();
  final DataSourceTransactionManager txm;
  final JdbcClient jdbc;
  final long endpoint;
  final long project1;
  final long project2;
  final long ann;
  final long bob;
  final long config;
  final long taxonomy;
  final long competencyC;
  final long competencyD;
  private int seq;

  ScoringDb() {
    ds.setJdbcUrl("jdbc:h2:mem:sc" + UUID.randomUUID() + ";MODE=Oracle;LOCK_TIMEOUT=10000");
    ds.setUsername("sa");
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    txm = new DataSourceTransactionManager(ds);
    endpoint = insert("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('GITLAB', 'gl', 'https://gl.example.internal')");
    project1 = insert("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
        + "VALUES (?, 1, 'g/a', 'ACTIVE')", endpoint);
    project2 = insert("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
        + "VALUES (?, 2, 'g/b', 'ACTIVE')", endpoint);
    ann = insert("INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) VALUES (?, 11, 'ann', 'Ann')",
        endpoint);
    bob = insert("INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) VALUES (?, 12, 'bob', 'Bob')",
        endpoint);
    config = insert("INSERT INTO model_config_version (model_identifier, endpoint_ref, prompt_version, schema_version, "
        + "transport) VALUES ('qwen', 'https://q', 'evidence-1', 'finding-1', 'HTTPS')");
    // RETIRED (immutable): a methodology can only be submitted against an ACTIVE or RETIRED taxonomy.
    taxonomy = insert("INSERT INTO taxonomy_version (name, status, approved_by, activated_at) "
        + "VALUES ('test', 'RETIRED', ?, CURRENT_TIMESTAMP)", user("taxonomy-approver"));
    long java = insert("INSERT INTO technology (taxonomy_version_id, code, name) VALUES (?, 'JAVA', 'Java')", taxonomy);
    long sql = insert("INSERT INTO technology (taxonomy_version_id, code, name) VALUES (?, 'SQL', 'SQL')", taxonomy);
    competencyC = insert("INSERT INTO competency (taxonomy_version_id, technology_id, code, name) VALUES (?, ?, 'C', 'C')",
        taxonomy, java);
    competencyD = insert("INSERT INTO competency (taxonomy_version_id, technology_id, code, name) VALUES (?, ?, 'D', 'D')",
        taxonomy, sql);
    insert("INSERT INTO competency_indicator (competency_id, code, name) VALUES (?, 'A', 'A')", competencyC);
    insert("INSERT INTO competency_indicator (competency_id, code, name) VALUES (?, 'B', 'B')", competencyC);
    insert("INSERT INTO competency_indicator (competency_id, code, name) VALUES (?, 'X', 'X')", competencyD);
  }

  /** Equal ECI weights; caps: attribution < 0.7 -> 50, sources < 2 -> 60, older than 730 days -> 40. */
  static final String ECI = "{\"weights\":{\"EVIDENCE_COVERAGE\":1,\"ATTRIBUTION_RELIABILITY\":1,"
      + "\"INDEPENDENT_CORROBORATION\":1,\"RECENCY\":1,\"VALIDATION_QUALITY\":1},\"minVerifiedShare\":0.5,"
      + "\"minAttribution\":0.7,\"attributionCap\":50,\"minSources\":2,\"targetSources\":3,\"corroborationCap\":60,"
      + "\"horizonDays\":1000,\"staleDays\":730,\"recencyCap\":40}";

  static String params(String rules, String gate, String weights) {
    return "{\"experimental\":true,\"mapping\":" + rules + ",\"sufficiency\":{\"*\":" + gate + "},\"weights\":{\"*\":"
        + weights + "},\"partialFactor\":0.5,\"decay\":0.5,\"pointsPerUnit\":2.5,\"eci\":{\"*\":" + ECI + "}}";
  }

  /** Copies the V36 generic level descriptors of the seeded pilot methodology onto the version given as the bind. */
  static final String SEED_LEVELS = "INSERT INTO level_descriptor (methodology_version_id, technology_code, "
      + "score_level, label, interpretation) SELECT ?, technology_code, score_level, label, interpretation "
      + "FROM level_descriptor WHERE methodology_version_id = (SELECT id FROM methodology_version "
      + "WHERE name = 'Pilot methodology (EXPERIMENTAL)')";

  long methodology(String name, String params) {
    long id = insert("INSERT INTO methodology_version (name, taxonomy_version_id, mapping_rule_version, params_json, "
        + "status) VALUES (?, ?, 'map-1', ?, 'DRAFT')", name, taxonomy, params);
    jdbc.sql(SEED_LEVELS).param(id).update();
    return id;
  }

  long methodology() {
    return methodology("m1", params(RULES, GATE, WEIGHTS));
  }

  /** A new merge request version in {@code project}, with an AUTHOR link for each developer. */
  long source(long project) {
    int n = ++seq;
    long object = insert("INSERT INTO source_object (endpoint_id, project_id, object_type, external_id) "
        + "VALUES (?, ?, 'MERGE_REQUEST', ?)", endpoint, project, "mr-" + n);
    long cursor = jdbc.sql("SELECT id FROM source_sync_cursor WHERE project_id = ?").param(project).query(Long.class)
        .optional().orElseGet(() -> insert("INSERT INTO source_sync_cursor (endpoint_id, project_id, cursor_type) "
            + "VALUES (?, ?, 'MERGE_REQUEST')", endpoint, project));
    long batch = insert("INSERT INTO collection_batch (cursor_id, object_count, started_at, finished_at) "
        + "VALUES (?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", cursor);
    return insert("INSERT INTO source_object_version (source_object_id, revision, content_fingerprint, event_time, "
        + "updated_time, batch_id, payload_json, diff_complete) VALUES (?, 1, ?, ?, CURRENT_TIMESTAMP, ?, '{}', 1)",
        object, String.format("%064d", n), EVENT_TIME, batch);
  }

  /** The next revision of the source object behind {@code version} (same merge request, same event time). */
  long revision(long version) {
    return insert("INSERT INTO source_object_version (source_object_id, revision, content_fingerprint, event_time, "
        + "updated_time, batch_id, payload_json, diff_complete) SELECT source_object_id, revision + 1, ?, event_time, "
        + "CURRENT_TIMESTAMP, batch_id, '{}', 1 FROM source_object_version WHERE id = ?",
        String.format("%064d", ++seq), version);
  }

  /** Accepted observation: attribution to {@code developer} and one validation with {@code outcome}. */
  long observation(long source, String claimType, long developer, double confidence, String outcome) {
    long id = insert("INSERT INTO technical_observation (object_version_id, claim_type, facts_json, extractor_version, "
        + "model_config_id, prompt_version, validator_version, input_fingerprint) VALUES (?, ?, ?, 'x1', ?, 'p', 'v1', ?)",
        source, claimType, "{\"technology\":\"language:java\"}", config, String.format("%064d", ++seq));
    attribute(id, source, developer, confidence);
    validate(id, outcome);
    return id;
  }

  void attribute(long observation, long source, long developer, double confidence) {
    long link = jdbc.sql("SELECT id FROM contribution_link WHERE object_version_id = ? AND developer_id = ?")
        .params(source, developer).query(Long.class).optional().orElseGet(() -> insert("INSERT INTO contribution_link "
            + "(object_version_id, developer_id, actor_key, role, provenance, confidence) "
            + "VALUES (?, ?, ?, 'AUTHOR', 'GITLAB_USER', 0.9)", source, developer, "DEV:" + developer));
    insert("INSERT INTO observation_attribution (observation_id, developer_id, contribution_link_id, confidence) "
        + "VALUES (?, ?, ?, ?)", observation, developer, link, confidence);
  }

  void validate(long observation, String outcome) {
    insert("INSERT INTO claim_validation (observation_id, outcome, reason_codes_json, validator_version) "
        + "VALUES (?, ?, '[]', 'v1')", observation, outcome);
  }

  long user(String username) {
    return insert("INSERT INTO app_user (username, display_name, password_hash) VALUES (?, ?, 'x')", username, username);
  }

  long count(String table) {
    return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
  }

  long insert(String sql, Object... params) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql(sql).params(List.of(params)).update(key, "id");
    return key.getKey().longValue();
  }

  @Override
  public void close() {
    ds.close();
  }
}
