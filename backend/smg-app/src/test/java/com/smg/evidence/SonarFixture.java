package com.smg.evidence;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A Sonar project linked to a GitLab project: collected issue and analysis revisions, SONAR_AUTHOR links as attribution
 * writes them, and merged merge requests of the GitLab project with their AUTHOR link (T41).
 */
public final class SonarFixture {
  public static final DateTimeFormatter SONAR_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ");
  /** A full commit sha, as an analysis revision exposes it. */
  public static final String SHA = "2a3f1b7c9d0e4f5a6b7c8d9e0f1a2b3c4d5e6f70";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final JdbcClient jdbc;
  private final long endpoint;
  private final long batch;
  private final long gitlabProject;
  private int seq;
  public final long link;
  public final String projectKey;

  /** {@code name} must be unique per database: it names the Sonar endpoint and project key. */
  public SonarFixture(JdbcClient jdbc, long gitlabProject, String name) {
    this.jdbc = jdbc;
    this.gitlabProject = gitlabProject;
    projectKey = name;
    endpoint = insert("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('SONARQUBE', ?, ?)", name,
        "https://" + name);
    long user = jdbc.sql("SELECT id FROM app_user ORDER BY id FETCH FIRST 1 ROWS ONLY").query(Long.class).optional()
        .orElseGet(() -> insert("INSERT INTO app_user (username, display_name, password_hash) VALUES (?, 'S', 'x')",
            name));
    link = insert("INSERT INTO sonar_project_link (endpoint_id, project_id, gitlab_project_ref, sonar_project_key, "
        + "created_by) VALUES (?, ?, ?, ?, ?)", endpoint, gitlabProject, "ref/" + name, name, user);
    long cursor = insert("INSERT INTO sonar_cursor (endpoint_id, project_key) VALUES (?, ?)", endpoint, name);
    batch = insert("INSERT INTO collection_batch (sonar_cursor_id, object_count, started_at, finished_at) "
        + "VALUES (?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", cursor);
  }

  /** The Sonar author {@code email} becomes a VERIFIED alias of {@code developer}. */
  public void verify(long developer, String email) {
    insert("INSERT INTO developer_alias (developer_id, alias_type, alias_value, verification, verified_key, basis) "
        + "VALUES (?, 'SONAR_AUTHOR', ?, 'VERIFIED', ?, 'MANUAL')", developer, email, "SONAR_AUTHOR:" + email);
  }

  /** A collected issue body: key, rule java:S2077, author and the optional type and resolution (FIXED closes it). */
  public static ObjectNode issue(String key, String type, String resolution, String author) {
    ObjectNode n = JSON.createObjectNode().put("key", key).put("rule", "java:S2077").put("author", author)
        .put("status", resolution == null ? "OPEN" : "CLOSED");
    if (type != null) {
      n.put("type", type);
    }
    if (resolution != null) {
      n.put("resolution", resolution);
    }
    return n;
  }

  /** {@link #issue} resolved FIXED and closed by the analysis at {@code closed}. */
  public static ObjectNode fixed(String key, String type, String author, OffsetDateTime closed) {
    return issue(key, type, "FIXED", author).put("closeDate", SONAR_TIME.format(closed));
  }

  /** The next revision of the issue, as the collector wraps it, with its SONAR_AUTHOR link as attribution writes it. */
  public long revision(ObjectNode issue, OffsetDateTime eventTime) {
    ObjectNode payload = JSON.createObjectNode().put("authorSource", "SCM_BLAME").put("attributionConfidence", "LOW");
    payload.set("issue", issue);
    long version = version("SONAR_ISSUE", "issue:" + issue.path("key").asString(), payload, eventTime);
    insert("INSERT INTO contribution_link (object_version_id, actor_key, role, provenance, confidence, "
        + "ambiguity_reason) VALUES (?, ?, 'SONAR_AUTHOR', 'SCM_BLAME', 0.30, "
        + "'SCM blame, not proof of introducing the issue')", version, "SONAR_AUTHOR:" + issue.path("author").asString());
    return version;
  }

  /** A collected analysis at {@code date}, exposing {@code revision} unless it is null. */
  public void analysis(String key, OffsetDateTime date, String revision) {
    ObjectNode n = JSON.createObjectNode().put("key", key).put("date", SONAR_TIME.format(date));
    if (revision != null) {
      n.put("revision", revision);
    }
    version("SONAR_ANALYSIS", "sonar_analysis:" + projectKey + ":" + key, n, date);
  }

  /** A merge request payload: its state, merge and squash commits (null: absent) and one commit. */
  public static ObjectNode mr(String state, String mergeSha, String squashSha, String commitSha) {
    ObjectNode payload = JSON.createObjectNode();
    payload.putObject("merge_request").put("state", state).put("merge_commit_sha", mergeSha)
        .put("squash_commit_sha", squashSha);
    payload.putArray("commits").addObject().put("id", commitSha);
    return payload;
  }

  /** A collected merge request of the GitLab project, authored by {@code developer} (GitLab user, 1.00; none: null). */
  public long mergeRequest(ObjectNode payload, Long developer) {
    long gitlabEndpoint = jdbc.sql("SELECT endpoint_id FROM gitlab_project WHERE id = ?").param(gitlabProject)
        .query(Long.class).single();
    long cursor = jdbc.sql("SELECT id FROM source_sync_cursor WHERE project_id = ? FETCH FIRST 1 ROWS ONLY")
        .param(gitlabProject).query(Long.class).optional().orElseGet(() -> insert("INSERT INTO source_sync_cursor "
            + "(endpoint_id, project_id, cursor_type) VALUES (?, ?, 'MERGE_REQUEST')", gitlabEndpoint, gitlabProject));
    long mrBatch = insert("INSERT INTO collection_batch (cursor_id, object_count, started_at, finished_at) "
        + "VALUES (?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", cursor);
    long object = insert("INSERT INTO source_object (endpoint_id, project_id, object_type, external_id) "
        + "VALUES (?, ?, 'MERGE_REQUEST', ?)", gitlabEndpoint, gitlabProject, "t41-mr-" + projectKey + "-" + ++seq);
    long version = insert("INSERT INTO source_object_version (source_object_id, revision, content_fingerprint, "
        + "event_time, updated_time, batch_id, payload_json, diff_complete) VALUES (?, 1, ?, CURRENT_TIMESTAMP, "
        + "CURRENT_TIMESTAMP, ?, ?, 1)", object, String.format("%064d", object), mrBatch, payload.toString());
    if (developer != null) {
      insert("INSERT INTO contribution_link (object_version_id, developer_id, actor_key, role, provenance, confidence) "
          + "VALUES (?, ?, ?, 'AUTHOR', 'GITLAB_USER', 1.00)", version, developer, "DEV:" + developer);
    }
    return version;
  }

  /** A coverage row of the collected project, as the collector records one per evidence kind. */
  public void coverage(String evidence, String status) {
    insert("INSERT INTO sonar_coverage (endpoint_id, project_key, evidence, status, object_count) "
        + "VALUES (?, ?, ?, ?, 0)", endpoint, projectKey, evidence, status);
  }

  private long version(String type, String externalId, ObjectNode payload, OffsetDateTime eventTime) {
    long object = jdbc.sql("SELECT id FROM source_object WHERE endpoint_id = ? AND external_id = ?")
        .params(endpoint, externalId).query(Long.class).optional().orElseGet(() -> insert("INSERT INTO source_object "
            + "(endpoint_id, sonar_project_link_id, object_type, external_id) VALUES (?, ?, ?, ?)", endpoint, link,
            type, externalId));
    int revision = jdbc.sql("SELECT COUNT(*) FROM source_object_version WHERE source_object_id = ?").param(object)
        .query(Integer.class).single() + 1;
    return insert("INSERT INTO source_object_version (source_object_id, revision, content_fingerprint, event_time, "
        + "updated_time, batch_id, payload_json) VALUES (?, ?, ?, ?, ?, ?, ?)", object, revision,
        String.format("%064d", object * 1000 + revision), eventTime, eventTime, batch, payload.toString());
  }

  private long insert(String sql, Object... params) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql(sql).params(List.of(params)).update(key, "id");
    return key.getKey().longValue();
  }
}
