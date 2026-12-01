package com.smg.evidence;

import com.zaxxer.hikari.HikariDataSource;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Fresh migrated H2 (MODE=Oracle): one MR version with a source, a test and a config file, its developer and AUTHOR
 * link, an ACTIVE taxonomy with one competency, the AI_ELIGIBLE extraction part, a model config and an attempt.
 */
final class EvidenceDb implements AutoCloseable {
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final String SOURCE = "src/main/java/Repo.java";
  static final String TEST = "src/test/java/RepoTest.java";
  static final String CONFIG = "src/main/resources/application.properties";
  static final String SOURCE_DIFF = "@@ -1,2 +1,5 @@\n class Repo {\n"
      + "+  String q = \"SELECT * FROM t WHERE id = ?\";\n"
      + "+  String bad = \"SELECT * FROM t WHERE id = \" + id;\n"
      + "+  void c() { consumer.commitSync(); }\n"
      + "-  old();\n }";
  static final String TEST_DIFF = "@@ -0,0 +1,3 @@\n+@Test\n+void works() {}\n+}";
  static final String CONFIG_DIFF = "@@ -1 +1,2 @@\n a=b\n+enable.auto.commit=false";

  final HikariDataSource ds = new HikariDataSource();
  final DataSourceTransactionManager txm;
  final JdbcClient jdbc;
  final Evidence evidence;
  final long version;
  final long developer;
  final long otherDeveloper;
  final long link;
  final long taxonomy;
  final long competency;
  final long result;
  final long config;
  final long attempt;

  EvidenceDb() {
    ds.setJdbcUrl("jdbc:h2:mem:ev" + UUID.randomUUID() + ";MODE=Oracle;LOCK_TIMEOUT=10000");
    ds.setUsername("sa");
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    txm = new DataSourceTransactionManager(ds);
    evidence = new Evidence(jdbc, txm);
    long endpoint = insert("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('GITLAB', 'gl', 'https://gl.example.internal')");
    long project = insert("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
        + "VALUES (?, 1, 'g/a', 'ACTIVE')", endpoint);
    long cursor = insert("INSERT INTO source_sync_cursor (endpoint_id, project_id, cursor_type) VALUES (?, ?, 'MERGE_REQUEST')",
        endpoint, project);
    long batch = insert("INSERT INTO collection_batch (cursor_id, object_count, started_at, finished_at) "
        + "VALUES (?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", cursor);
    long object = insert("INSERT INTO source_object (endpoint_id, project_id, object_type, external_id) "
        + "VALUES (?, ?, 'MERGE_REQUEST', 'mr-7')", endpoint, project);
    ObjectNode payload = JSON.createObjectNode();
    var changes = payload.putObject("changes").putArray("changes");
    changes.addObject().put("new_path", SOURCE).put("diff", SOURCE_DIFF);
    changes.addObject().put("new_path", TEST).put("diff", TEST_DIFF);
    changes.addObject().put("new_path", CONFIG).put("diff", CONFIG_DIFF);
    version = insert("INSERT INTO source_object_version (source_object_id, revision, content_fingerprint, event_time, "
        + "updated_time, batch_id, payload_json, diff_complete) VALUES (?, 3, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, ?, ?, 1)",
        object, "f".repeat(64), batch, payload.toString());
    developer = insert("INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) VALUES (?, 11, 'ann', 'Ann')",
        endpoint);
    otherDeveloper = insert("INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) "
        + "VALUES (?, 12, 'bob', 'Bob')", endpoint);
    insert("INSERT INTO contribution_link (object_version_id, developer_id, actor_key, role, provenance, confidence) "
        + "VALUES (?, ?, ?, 'AUTHOR', 'COMMIT_METADATA', 0.60)", version, developer, "DEV:" + developer);
    link = insert("INSERT INTO contribution_link (object_version_id, developer_id, actor_key, role, provenance, confidence) "
        + "VALUES (?, ?, ?, 'AUTHOR', 'GITLAB_USER', 0.95)", version, developer, "DEV:" + developer);
    insert("INSERT INTO contribution_link (object_version_id, developer_id, actor_key, role, provenance, confidence) "
        + "VALUES (?, ?, ?, 'REVIEWER', 'GITLAB_USER', 0.9)", version, otherDeveloper, "DEV:" + otherDeveloper);
    jdbc.sql("INSERT INTO app_user (id, username, display_name, password_hash) VALUES (1, 'u', 'U', '{bcrypt}x')").update();
    taxonomy = insert("INSERT INTO taxonomy_version (name, status, active_slot, approved_by, activated_at) "
        + "VALUES ('t1', 'ACTIVE', 1, 1, CURRENT_TIMESTAMP)");
    long tech = insert("INSERT INTO technology (taxonomy_version_id, code, name) VALUES (?, 'JAVA', 'Java')", taxonomy);
    competency = insert("INSERT INTO competency (taxonomy_version_id, technology_id, code, name) "
        + "VALUES (?, ?, 'JAVA_DATA', 'Java data access')", taxonomy, tech);
    ObjectNode facts = JSON.createObjectNode();
    var files = facts.putArray("files");
    files.addObject().put("path", SOURCE).put("category", "SOURCE").putArray("technologies").add("language:java");
    files.addObject().put("path", TEST).put("category", "TEST").putArray("technologies").add("language:java")
        .add("test:junit");
    files.addObject().put("path", CONFIG).put("category", "CONFIG").putArray("technologies");
    facts.putArray("contributors").add("AUTHOR:DEV:" + developer);
    result = insert("INSERT INTO extraction_result (object_version_id, extractor_version, part_no, part_count, decision, "
        + "est_prompt_tokens, input_fingerprint, facts_json) VALUES (?, 'x1', 1, 1, 'AI_ELIGIBLE', 10, ?, ?)",
        version, "a".repeat(64), facts.toString());
    config = insert("INSERT INTO model_config_version (model_identifier, endpoint_ref, prompt_version, schema_version, "
        + "transport) VALUES ('qwen', 'https://q', 'evidence-1', 'finding-1', 'HTTPS')");
    long task = insert("INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, max_attempts) "
        + "VALUES ('seed', 'ANALYZE', 'SUCCEEDED', 3)");
    attempt = attempt(task, config);
  }

  long attempt(long task, long modelConfig) {
    return attempt(task, modelConfig, "PRIMARY");
  }

  long attempt(long task, long modelConfig, String mode) {
    return insert("INSERT INTO task_attempt (task_id, model_config_id, attempt_mode, status, latency_ms, started_at) "
        + "VALUES (?, ?, ?, 'SUCCEEDED', 1, CURRENT_TIMESTAMP)", task, modelConfig, mode);
  }

  /** The CPU fallback's model config. */
  long fallbackConfig() {
    return insert("INSERT INTO model_config_version (model_identifier, endpoint_ref, prompt_version, "
        + "schema_version, transport) VALUES ('cpu', 'https://f', 'evidence-1', 'finding-1', 'HTTPS')");
  }

  /** An ANALYZE task row for the part, as the pipeline would have created it. */
  long analyzeTask(String kind, long modelConfig) {
    return insert("INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, max_attempts) "
        + "VALUES (?, 'ANALYZE', 'SUCCEEDED', 3)", kind + ":" + result + ":" + modelConfig + ":1.1.0");
  }

  List<Long> versions() {
    return List.of(version);
  }

  Part part() {
    return Part.load(jdbc, result);
  }

  /** A valid finding on the source file's parameterized query (lines 1-2). */
  ObjectNode finding() {
    return JSON.createObjectNode().put("objectVersionId", version).put("path", SOURCE).put("lineFrom", 1)
        .put("lineTo", 2).put("developerId", developer).put("contributionType", "AUTHOR")
        .put("technology", "language:java").put("competencyId", competency).put("taxonomyVersionId", taxonomy)
        .put("claimType", "PARAMETERIZED_SQL").put("action", "Binds the id as a JDBC placeholder")
        .put("complexityRationale", "simple").put("corroboration", "language:java").put("confidence", 0.8)
        .put("limitations", "");
  }

  Finding parsed(ObjectNode node) {
    return Finding.of(node);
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
