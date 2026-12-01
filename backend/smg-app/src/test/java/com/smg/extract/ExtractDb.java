package com.smg.extract;

import com.zaxxer.hikari.HikariDataSource;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Fresh migrated H2 (MODE=Oracle) with one GitLab project, plus MR payload builders. */
final class ExtractDb implements AutoCloseable {
  static final JsonMapper JSON = JsonMapper.builder().build();

  final HikariDataSource ds = new HikariDataSource();
  final JdbcClient jdbc;
  private final long endpoint;
  private final long project;
  private final long batch;
  private int seq;

  ExtractDb() {
    ds.setJdbcUrl("jdbc:h2:mem:ex" + UUID.randomUUID() + ";MODE=Oracle;LOCK_TIMEOUT=10000");
    ds.setUsername("sa");
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    endpoint = insert("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('GITLAB', 'gl', 'https://gl.example.internal')");
    project = insert("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
        + "VALUES (?, 1, 'g/a', 'ACTIVE')", endpoint);
    long cursor = insert("INSERT INTO source_sync_cursor (endpoint_id, project_id, cursor_type) VALUES (?, ?, 'MERGE_REQUEST')",
        endpoint, project);
    batch = insert("INSERT INTO collection_batch (cursor_id, object_count, started_at, finished_at) "
        + "VALUES (?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", cursor);
  }

  /** Stores a new attributed object version of {@code type}; returns the version id. */
  long version(String type, String payload, boolean attributed) {
    long object = insert("INSERT INTO source_object (endpoint_id, project_id, object_type, external_id) VALUES (?, ?, ?, ?)",
        endpoint, project, type, "x" + (++seq));
    long version = insert("INSERT INTO source_object_version (source_object_id, revision, content_fingerprint, event_time, "
        + "updated_time, batch_id, payload_json, diff_complete) VALUES (?, 1, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, ?, ?, 1)",
        object, "f".repeat(64), batch, payload);
    if (attributed) {
      jdbc.sql("INSERT INTO attribution_state (object_version_id, link_count) VALUES (?, 0)").param(version).update();
    }
    return version;
  }

  long mr(ObjectNode payload) {
    return version("MERGE_REQUEST", payload.toString(), true);
  }

  void link(long version, String role, String actor) {
    jdbc.sql("INSERT INTO contribution_link (object_version_id, actor_key, role, provenance, confidence) "
        + "VALUES (?, ?, ?, 'COMMIT_METADATA', 0.9)").params(version, actor, role).update();
  }

  /** Rows of a version as "part/count decision reasons tokens dup", ordered by part. */
  List<String> rows(long version) {
    return jdbc.sql("SELECT part_no || '/' || part_count || ' ' || decision || ' ' || COALESCE(skip_reasons, '-') || ' ' "
        + "|| est_prompt_tokens || ' ' || COALESCE(TO_CHAR(duplicate_of_id), '-') FROM extraction_result "
        + "WHERE object_version_id = ? ORDER BY extractor_version, part_no").param(version).query(String.class).list();
  }

  List<String> facts(long version) {
    return jdbc.sql("SELECT facts_json FROM extraction_result WHERE object_version_id = ? ORDER BY part_no")
        .param(version).query(String.class).list();
  }

  long count(String sql) {
    return jdbc.sql(sql).query(Long.class).single();
  }

  private long insert(String sql, Object... params) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql(sql).params(List.of(params)).update(key, "id");
    return key.getKey().longValue();
  }

  // ---- payload builders ------------------------------------------------------------------------------------------
  static ObjectNode file(String path, String diff) {
    return JSON.createObjectNode().put("old_path", path).put("new_path", path).put("renamed_file", false)
        .put("diff", diff);
  }

  static ObjectNode note(String body, String path, boolean system) {
    ObjectNode n = JSON.createObjectNode().put("body", body).put("system", system);
    if (path != null) {
      n.putObject("position").put("new_path", path);
    }
    return n;
  }

  /** MR payload with iid 7, one commit "c1", the files and one discussion holding the notes. */
  static ObjectNode mr(List<ObjectNode> files, ObjectNode... notes) {
    ObjectNode p = JSON.createObjectNode();
    p.putObject("merge_request").put("iid", 7);
    p.putArray("commits").addObject().put("id", "c1");
    ArrayNode changes = p.putObject("changes").putArray("changes");
    files.forEach(changes::add);
    ArrayNode n = p.putArray("discussions").addObject().putArray("notes");
    for (ObjectNode note : notes) {
      n.add(note);
    }
    return p;
  }

  @Override
  public void close() {
    ds.close();
  }
}
