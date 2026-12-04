package com.smg.assessment;

import com.zaxxer.hikari.HikariDataSource;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

/**
 * Fresh migrated H2 (MODE=Oracle): ACTIVE projects g/a, g/b and gx/c, an EXCLUDED project g/old, ACTIVE developers
 * ann and bob, a MERGED developer, and the user "op".
 */
final class AssessmentDb implements AutoCloseable {
  final HikariDataSource ds = new HikariDataSource();
  final DataSourceTransactionManager txm;
  final JdbcClient jdbc;
  final long endpoint;
  final long ga;
  final long gb;
  final long gxc;
  final long old;
  final long ann;
  final long bob;
  final long merged;

  AssessmentDb() {
    ds.setJdbcUrl("jdbc:h2:mem:as" + UUID.randomUUID() + ";MODE=Oracle;LOCK_TIMEOUT=10000");
    ds.setUsername("sa");
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    txm = new DataSourceTransactionManager(ds);
    endpoint = insert("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('GITLAB', 'gl', 'https://gl.example.internal')");
    ga = project(1, "g/a", "ACTIVE");
    gb = project(2, "g/b", "ACTIVE");
    gxc = project(3, "gx/c", "ACTIVE");
    old = project(4, "g/old", "EXCLUDED");
    ann = developer(11, "ann");
    bob = developer(12, "bob");
    long dup = developer(13, "ann2");
    jdbc.sql("UPDATE developer SET status = 'MERGED', merged_into_id = ? WHERE id = ?").params(ann, dup).update();
    merged = dup;
    insert("INSERT INTO app_user (username, display_name, password_hash) VALUES ('op', 'op', 'x')");
  }

  long project(long gitlabId, String path, String status) {
    return insert("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
        + "VALUES (?, ?, ?, ?)", endpoint, gitlabId, path, status);
  }

  long developer(long gitlabId, String username) {
    return insert("INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) VALUES (?, ?, ?, ?)",
        endpoint, gitlabId, username, username);
  }

  private int seq;

  /** A source version in {@code project} at {@code eventTime}, authored by {@code developer}. */
  void contribution(long project, long developer, java.time.OffsetDateTime eventTime) {
    int n = ++seq;
    long object = insert("INSERT INTO source_object (endpoint_id, project_id, object_type, external_id) "
        + "VALUES (?, ?, 'MERGE_REQUEST', ?)", endpoint, project, "mr-" + n);
    long cursor = jdbc.sql("SELECT id FROM source_sync_cursor WHERE project_id = ?").param(project).query(Long.class)
        .optional().orElseGet(() -> insert("INSERT INTO source_sync_cursor (endpoint_id, project_id, cursor_type) "
            + "VALUES (?, ?, 'MERGE_REQUEST')", endpoint, project));
    long batch = insert("INSERT INTO collection_batch (cursor_id, object_count, started_at, finished_at) "
        + "VALUES (?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", cursor);
    long version = insert("INSERT INTO source_object_version (source_object_id, revision, content_fingerprint, "
        + "event_time, updated_time, batch_id, payload_json, diff_complete) VALUES (?, 1, ?, ?, CURRENT_TIMESTAMP, ?, "
        + "'{}', 1)", object, String.format("%064d", n), eventTime, batch);
    insert("INSERT INTO contribution_link (object_version_id, developer_id, actor_key, role, provenance, confidence) "
        + "VALUES (?, ?, ?, 'AUTHOR', 'GITLAB_USER', 0.9)", version, developer, "DEV:" + developer);
  }

  /** An ACTIVE methodology on a fresh taxonomy. */
  long activeMethodology() {
    long taxonomy = insert("INSERT INTO taxonomy_version (name, status) VALUES ('t', 'DRAFT')");
    return insert("INSERT INTO methodology_version (name, taxonomy_version_id, mapping_rule_version, params_json, "
        + "status, active_slot, activated_at) VALUES ('m', ?, 'r', '{}', 'ACTIVE', 1, CURRENT_TIMESTAMP)", taxonomy);
  }

  List<String> members(String table, long run) {
    String column = table.equals("run_scope_project") ? "project_id" : "developer_id";
    return jdbc.sql("SELECT " + column + " || ':' || inclusion_reason FROM " + table + " WHERE run_id = ? ORDER BY "
        + column).param(run).query(String.class).list();
  }

  long count(String sql, Object... params) {
    return jdbc.sql(sql).params(java.util.Arrays.asList(params)).query(Long.class).single();
  }

  long insert(String sql, Object... params) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql(sql).params(java.util.Arrays.asList(params)).update(key, "id");
    return key.getKey().longValue();
  }

  @Override
  public void close() {
    ds.close();
  }
}
