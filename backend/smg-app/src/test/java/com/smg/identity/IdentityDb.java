package com.smg.identity;

import static org.mockito.Mockito.mock;

import com.smg.audit.AuditService;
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

/** Fresh migrated H2 (MODE=Oracle) with two GitLab endpoints, one Sonar endpoint and the identity services. */
final class IdentityDb implements AutoCloseable {
  static final JsonMapper JSON = JsonMapper.builder().build();

  final HikariDataSource ds = new HikariDataSource();
  final JdbcClient jdbc;
  final AuditService audit = mock(AuditService.class);
  final IdentityResolver resolver;
  final Attribution attribution;
  final IdentityService identities;
  final long gitlab;
  final long gitlab2;
  final long sonar;
  private int seq;

  IdentityDb() {
    ds.setJdbcUrl("jdbc:h2:mem:id" + UUID.randomUUID() + ";MODE=Oracle;LOCK_TIMEOUT=10000");
    ds.setUsername("sa");
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    resolver = new IdentityResolver(jdbc);
    attribution = new Attribution(jdbc, resolver);
    identities = new IdentityService(jdbc, audit, resolver);
    gitlab = endpoint("GITLAB", "gl1");
    gitlab2 = endpoint("GITLAB", "gl2");
    sonar = endpoint("SONARQUBE", "sq");
    jdbc.sql("INSERT INTO app_user (id, username, display_name, password_hash) VALUES (1, 'u', 'U', '{bcrypt}x')").update();
  }

  private long endpoint(String kind, String name) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql("INSERT INTO source_endpoint (kind, name, base_url) VALUES (?, ?, ?)")
        .params(kind, name, "https://" + name + ".example.internal").update(key, "id");
    return key.getKey().longValue();
  }

  long project(long endpoint, String path) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
        + "VALUES (?, ?, ?, 'ACTIVE')").params(endpoint, ++seq, path).update(key, "id");
    return key.getKey().longValue();
  }

  long sonarLink(String gitlabRef, String key) {
    KeyHolder k = new GeneratedKeyHolder();
    jdbc.sql("INSERT INTO sonar_project_link (endpoint_id, gitlab_project_ref, project_id, sonar_project_key, created_by) "
        + "VALUES (?, ?, ?, ?, 1)").params(sonar, gitlabRef, project(gitlab, gitlabRef), key).update(k, "id");
    return k.getKey().longValue();
  }

  /** Stores one version of a new GitLab object in {@code project}; returns the version id. */
  long version(long project, String type, String payload) {
    long endpoint = jdbc.sql("SELECT endpoint_id FROM gitlab_project WHERE id = ?").param(project).query(Long.class).single();
    long cursor = jdbc.sql("SELECT id FROM source_sync_cursor WHERE project_id = ?").param(project).query(Long.class)
        .optional().orElseGet(() -> insert("INSERT INTO source_sync_cursor (endpoint_id, project_id, cursor_type) "
            + "VALUES (?, ?, 'COMMIT')", endpoint, project));
    long batch = insert("INSERT INTO collection_batch (cursor_id, object_count, started_at, finished_at) "
        + "VALUES (?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", cursor);
    long object = insert("INSERT INTO source_object (endpoint_id, project_id, object_type, external_id) VALUES (?, ?, ?, ?)",
        endpoint, project, type, "x" + (++seq));
    return versionOf(object, batch, payload);
  }

  /** Stores one version of a new Sonar object under {@code link}. */
  long sonarVersion(long link, String type, String payload) {
    long cursor = insert("INSERT INTO sonar_cursor (endpoint_id, project_key) VALUES (?, ?)", sonar, "k" + (++seq));
    long batch = insert("INSERT INTO collection_batch (sonar_cursor_id, object_count, started_at, finished_at) "
        + "VALUES (?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", cursor);
    long object = insert("INSERT INTO source_object (endpoint_id, sonar_project_link_id, object_type, external_id) "
        + "VALUES (?, ?, ?, ?)", sonar, link, type, "s" + (++seq));
    return versionOf(object, batch, payload);
  }

  private long versionOf(long object, long batch, String payload) {
    return insert("INSERT INTO source_object_version (source_object_id, revision, content_fingerprint, event_time, "
        + "updated_time, batch_id, payload_json) VALUES (?, 1, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, ?, ?)",
        object, "f".repeat(64), batch, payload);
  }

  private long insert(String sql, Object... params) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql(sql).params(List.of(params)).update(key, "id");
    return key.getKey().longValue();
  }

  long count(String sql, Object... params) {
    return jdbc.sql(sql).params(List.of(params)).query(Long.class).single();
  }

  /** Links of a version as "ROLE|PROVENANCE|actor|confidence|reason", actor = username for user links. */
  List<String> links(long version) {
    return jdbc.sql("SELECT l.role || '|' || l.provenance || '|' || COALESCE(d.username, l.actor_key) || '|' "
        + "|| TO_CHAR(l.confidence, 'FM0.00') || '|' || COALESCE(l.ambiguity_reason, '-') FROM contribution_link l "
        + "LEFT JOIN developer d ON d.id = l.developer_id WHERE l.object_version_id = ? ORDER BY l.id")
        .param(version).query(String.class).list();
  }

  long developerId(String username) {
    return jdbc.sql("SELECT id FROM developer WHERE username = ?").param(username).query(Long.class).single();
  }

  /** Aliases of a value as "verification|basis|developer username or -|reason". */
  List<String> aliases(String type, String value) {
    return jdbc.sql("SELECT a.verification || '|' || a.basis || '|' || COALESCE(d.username, '-') || '|' "
        + "|| COALESCE(a.ambiguity_reason, '-') FROM developer_alias a LEFT JOIN developer d ON d.id = a.developer_id "
        + "WHERE a.alias_type = ? AND a.alias_value = ? ORDER BY a.id").params(type, value).query(String.class).list();
  }

  long aliasId(String type, String value, String username) {
    return jdbc.sql("SELECT a.id FROM developer_alias a LEFT JOIN developer d ON d.id = a.developer_id WHERE "
        + "a.alias_type = ? AND a.alias_value = ? AND COALESCE(d.username, '-') = ?").params(type, value, username)
        .query(Long.class).single();
  }

  // ---- payload builders ------------------------------------------------------------------------------------------
  static ObjectNode user(long id, String username, String name) {
    return JSON.createObjectNode().put("id", id).put("username", username).put("name", name);
  }

  static ObjectNode commit(String authorName, String authorEmail, String committerEmail, String message) {
    return JSON.createObjectNode().put("id", "c" + authorEmail).put("author_name", authorName)
        .put("author_email", authorEmail).put("committer_name", "Committer").put("committer_email", committerEmail)
        .put("message", message);
  }

  static ObjectNode mr(ObjectNode author, String state, boolean squash) {
    ObjectNode mr = JSON.createObjectNode().put("state", state).put("squash", squash);
    mr.set("author", author);
    ObjectNode p = JSON.createObjectNode();
    p.set("merge_request", mr);
    return p;
  }

  static ObjectNode note(ObjectNode author, boolean system) {
    ObjectNode n = JSON.createObjectNode().put("system", system);
    n.set("author", author);
    return n;
  }

  static ArrayNode array(Object... nodes) {
    ArrayNode a = JSON.createArrayNode();
    for (Object n : nodes) {
      a.add((tools.jackson.databind.JsonNode) n);
    }
    return a;
  }

  @Override
  public void close() {
    ds.close();
  }
}
