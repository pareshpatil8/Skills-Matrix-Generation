package com.smg.ingest.gitlab;

import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import com.smg.orchestration.TaskHandler;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Completes a merge request version whose API diff was truncated (CR-04, PR-F053): fetches the diff with git and
 * stores it as the next revision of the same object with {@code diff_complete = 1}. On failure the version stays
 * incomplete, the task records the reason and the coverage item {@code GIT_DIFF:<object id>} becomes UNAVAILABLE. Nothing is
 * ever invented: without usable commit ids there is no fetch.
 */
@Component
class GitFetchDiffTask implements TaskHandler {
  static final String TASK_TYPE = "GIT_FETCH_DIFF";
  private static final String COVERAGE = "GIT_DIFF";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private record Version(long objectId, int revision, long batchId, OffsetDateTime event, OffsetDateTime updated,
      String payload, Integer diffComplete, long endpointId, long projectId, String path, int latest) {}

  private final GitLabEndpoints endpoints;
  private final GitDiffFetcher fetcher;
  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final TaskEngine engine;
  private final Clock clock;
  private final int maxPayloadBytes;

  @Autowired
  GitFetchDiffTask(GitLabEndpoints endpoints, GitDiffFetcher fetcher, DataSource dataSource,
      PlatformTransactionManager txManager, TaskEngine engine,
      @Value("${smg.gitlab.max-revision-payload-bytes:" + RevisionPayload.DEFAULT_CAP + "}") int maxPayloadBytes) {
    this(endpoints, fetcher, dataSource, txManager, engine, Clock.systemUTC(), maxPayloadBytes);
  }

  GitFetchDiffTask(GitLabEndpoints endpoints, GitDiffFetcher fetcher, DataSource dataSource,
      PlatformTransactionManager txManager, TaskEngine engine, Clock clock) {
    this(endpoints, fetcher, dataSource, txManager, engine, clock, RevisionPayload.DEFAULT_CAP);
  }

  GitFetchDiffTask(GitLabEndpoints endpoints, GitDiffFetcher fetcher, DataSource dataSource,
      PlatformTransactionManager txManager, TaskEngine engine, Clock clock, int maxPayloadBytes) {
    RevisionPayload.checkCap(maxPayloadBytes);
    this.maxPayloadBytes = maxPayloadBytes;
    this.endpoints = endpoints;
    this.fetcher = fetcher;
    this.jdbc = JdbcClient.create(dataSource);
    this.tx = new TransactionTemplate(txManager);
    this.engine = engine;
    this.clock = clock;
  }

  /** One task per truncated version; submitting it again is a no-op. */
  void submit(long versionId) {
    try {
      engine.create("gitfetch:" + versionId, TASK_TYPE, 0, Set.of());
    } catch (DuplicateKeyException already) {
      // the same version is already queued, running or done
    }
  }

  @Override
  public String taskType() {
    return TASK_TYPE;
  }

  @Override
  public void run(Lease lease) {
    long versionId = Long.parseLong(lease.fingerprint().substring("gitfetch:".length()));
    engine.start(lease);
    Version v = jdbc.sql("SELECT v.source_object_id, v.revision, v.batch_id, v.event_time, v.updated_time, "
        + "v.payload_json, v.diff_complete, o.endpoint_id, o.project_id, p.path_with_namespace, "
        + "(SELECT MAX(x.revision) FROM source_object_version x WHERE x.source_object_id = v.source_object_id) "
        + "FROM source_object_version v JOIN source_object o ON o.id = v.source_object_id "
        + "JOIN gitlab_project p ON p.id = o.project_id WHERE v.id = ?").param(versionId)
        .query((rs, n) -> new Version(rs.getLong(1), rs.getInt(2), rs.getLong(3),
            rs.getObject(4, OffsetDateTime.class), rs.getObject(5, OffsetDateTime.class), rs.getString(6),
            rs.getObject(7, Integer.class), rs.getLong(8), rs.getLong(9), rs.getString(10), rs.getInt(11)))
        .single();
    if (v.diffComplete() == null || v.diffComplete() != 0 || v.latest() != v.revision()) {
      engine.beginValidation(lease);
      engine.complete(lease, "{\"skipped\":\"version is complete or superseded\"}"); // a newer revision has its own task
      return;
    }
    ObjectNode payload = (ObjectNode) JSON.readTree(v.payload());
    JsonNode refs = refs(payload);
    try {
      GitLabEndpoints.Endpoint endpoint = endpoints.open(v.endpointId());
      String diff = fetcher.diff(endpoint.client().remote(v.path()), endpoint.client().token(),
          refs.path("base_sha").asString(""), refs.path("head_sha").asString(""));
      payload.put("git_diff", diff);
      tx.executeWithoutResult(s -> store(v, payload, lease.taskId()));
      engine.beginValidation(lease);
      engine.complete(lease, "{}");
    } catch (GitLabException e) {
      engine.fail(lease, e.getMessage(), e.retryable());
    } catch (GitFetchException e) {
      tx.executeWithoutResult(s -> coverage(v, "UNAVAILABLE", lease.taskId()));
      engine.fail(lease, e.getMessage(), e.retryable);
    }
  }

  /** {@code diff_refs} of the changes response, else of the merge request; absent refs fail validation in the fetcher. */
  private static JsonNode refs(ObjectNode payload) {
    JsonNode changes = payload.path("changes").path("diff_refs");
    return changes.isObject() ? changes : payload.path("merge_request").path("diff_refs");
  }

  private void store(Version v, ObjectNode payload, long taskId) {
    Map<String, String> git = GitDiffSplit.of(payload);
    for (JsonNode file : payload.path("changes").path("changes")) { // the git diff replaces the truncated API diff
      if (file instanceof ObjectNode o && git.containsKey(o.path("new_path").asString())) {
        o.remove("diff");
      }
    }
    RevisionPayload.Stored stored = RevisionPayload.cap(payload, maxPayloadBytes);
    jdbc.sql("INSERT INTO source_object_version (source_object_id, revision, content_fingerprint, event_time, "
            + "updated_time, batch_id, payload_json, diff_complete, diff_incomplete_reason) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")
        .params(v.objectId(), v.revision() + 1, GitLabCollector.digest("SHA-256", stored.json()), v.event(),
            v.updated(), v.batchId(), stored.json(), stored.capped() ? 0 : 1,
            stored.capped() ? RevisionPayload.CAPPED_REASON : null)
        .update();
    coverage(v, stored.capped() ? "TRUNCATED" : "COLLECTED", taskId);
  }

  /** One coverage item per merge request ({@code GIT_DIFF:<object id>}): one MR's success never hides another's gap. */
  private void coverage(Version v, String status, long taskId) {
    long projectId = v.projectId();
    String item = COVERAGE + ":" + v.objectId();
    OffsetDateTime now = OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
    if (jdbc.sql("UPDATE collection_coverage SET status = ?, task_id = ?, updated_at = ? "
        + "WHERE project_id = ? AND item = ?").params(status, taskId, now, projectId, item).update() == 0) {
      jdbc.sql("INSERT INTO collection_coverage (project_id, item, status, task_id, updated_at) "
          + "VALUES (?, ?, ?, ?, ?)").params(projectId, item, status, taskId, now).update();
    }
  }
}
