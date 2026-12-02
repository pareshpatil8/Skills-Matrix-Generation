package com.smg.ingest.gitlab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.smg.audit.AuditService;
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.JsonNode;

class GitFetchDiffTaskTest {
  @TempDir
  Path tmp;

  final GitRepo repo;
  final IngestDb db;
  final TaskEngine engine;
  final GitFetchDiffTask task;
  final GitDiffFetcher fetcher;
  final long projectId;
  final long batchId;
  long objects;

  GitFetchDiffTaskTest(@TempDir Path repoDir) {
    repo = new GitRepo(repoDir, "two");
    db = new IngestDb(repo.baseUrl());
    engine = EngineFixture.engine(db.ds, db.clock);
    fetcher = new GitDiffFetcher(mock(AuditService.class), repoDir.resolve("cache"),
        Duration.ofSeconds(30), 10_000_000, 1, Duration.ofHours(1), "file", Clock.systemUTC());
    task = new GitFetchDiffTask(db.endpoints(d -> { }), fetcher, db.ds, new DataSourceTransactionManager(db.ds), engine,
        db.clock);
    db.jdbc.sql("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
        + "VALUES (?, 4, 'g/p4', 'ACTIVE')").param(db.endpointId).update();
    projectId = db.count("SELECT id FROM gitlab_project");
    db.jdbc.sql("INSERT INTO source_sync_cursor (endpoint_id, project_id, cursor_type) VALUES (?, ?, 'MERGE_REQUEST')")
        .params(db.endpointId, projectId).update();
    db.jdbc.sql("INSERT INTO collection_batch (cursor_id, object_count, started_at, finished_at) "
        + "SELECT id, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP FROM source_sync_cursor").update();
    batchId = db.count("SELECT id FROM collection_batch");
  }

  @AfterEach
  void stop() {
    db.close();
  }

  String refs(String base, String head) {
    return "{\"base_sha\":\"" + base + "\",\"head_sha\":\"" + head + "\"}";
  }

  /** Revision 1 of a new MR; {@code complete} 0 gets a reason. Returns the version id. */
  long version(String payload, Integer complete) {
    long object = ++objects;
    db.jdbc.sql("INSERT INTO source_object (endpoint_id, project_id, object_type, external_id) "
        + "VALUES (?, ?, 'MERGE_REQUEST', ?)").params(db.endpointId, projectId, "mr" + object).update();
    long objectId = db.count("SELECT id FROM source_object WHERE external_id = ?", "mr" + object);
    return addRevision(objectId, 1, payload, complete);
  }

  long addRevision(long objectId, int revision, String payload, Integer complete) {
    db.jdbc.sql("INSERT INTO source_object_version (source_object_id, revision, content_fingerprint, event_time, "
        + "updated_time, batch_id, payload_json, diff_complete, diff_incomplete_reason) VALUES "
        + "(?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, ?, ?, ?, ?)")
        .params(objectId, revision, "f".repeat(63) + revision, batchId, payload, complete,
            Integer.valueOf(0).equals(complete) ? "truncated by GitLab diff limits" : null).update();
    return db.count("SELECT id FROM source_object_version WHERE source_object_id = ? AND revision = ?", objectId,
        revision);
  }

  Lease claim(long versionId) {
    task.submit(versionId);
    return engine.claimNext("w1", Duration.ofMinutes(5)).orElseThrow();
  }

  String state(long versionId) {
    return db.jdbc.sql("SELECT state FROM analysis_task WHERE compatibility_fingerprint = ?")
        .param("gitfetch:" + versionId).query(String.class).single();
  }

  String error(long versionId) {
    return db.jdbc.sql("SELECT last_error FROM analysis_task WHERE compatibility_fingerprint = ?")
        .param("gitfetch:" + versionId).query(String.class).single();
  }

  String coverage() {
    return db.jdbc.sql("SELECT status FROM collection_coverage WHERE project_id = ? AND item = 'GIT_DIFF:' || ?")
        .params(projectId, objects).query(String.class).single();
  }

  long revisions() {
    return db.count("SELECT COUNT(*) FROM source_object_version");
  }

  @Test
  void storesTheGitDiffAsTheNextRevisionAndThenRecordsFailureCoverage() {
    long v1 = version("{\"changes\":{\"overflow\":true,\"diff_refs\":" + refs(repo.base, repo.head) + "}}", 0);
    Lease lease = claim(v1);
    task.run(lease);
    assertThat(state(v1)).isEqualTo("SUCCEEDED");
    assertThat(revisions()).isEqualTo(2);
    assertThat(db.jdbc.sql("SELECT diff_complete || ':' || COALESCE(diff_incomplete_reason, '-') FROM "
        + "source_object_version WHERE revision = 2").query(String.class).single()).isEqualTo("1:-");
    assertThat(db.jdbc.sql("SELECT payload_json FROM source_object_version WHERE revision = 2")
        .query(String.class).single()).contains("\"overflow\":true", "\"git_diff\":\"diff --git", "+two");
    assertThat(db.jdbc.sql("SELECT payload_json FROM source_object_version WHERE revision = 1")
        .query(String.class).single()).doesNotContain("git_diff");
    assertThat(db.jdbc.sql("SELECT content_fingerprint FROM source_object_version WHERE revision = 2")
        .query(String.class).single()).isEqualTo(GitLabCollector.digest("SHA-256", db.jdbc.sql(
        "SELECT payload_json FROM source_object_version WHERE revision = 2").query(String.class).single()));
    assertThat(coverage()).isEqualTo("COLLECTED");

    // a missing commit: no new version, reason on the task, coverage UNAVAILABLE (update path of the coverage row)
    long v2 = version("{\"changes\":{\"diff_refs\":" + refs(repo.base, "d".repeat(40)) + "}}", 0);
    task.run(claim(v2));
    assertThat(state(v2)).isEqualTo("FAILED_TERMINAL");
    assertThat(error(v2)).isEqualTo("git fetch failed (exit 128)");
    assertThat(revisions()).isEqualTo(3);
    assertThat(coverage()).isEqualTo("UNAVAILABLE");
  }

  @Test
  void coverageIsPerMergeRequestSoOneSuccessNeverHidesAnotherGap() {
    long bad = version("{\"changes\":{\"diff_refs\":" + refs(repo.base, "d".repeat(40)) + "}}", 0);
    task.run(claim(bad));
    long failed = objects;
    long good = version("{\"changes\":{\"diff_refs\":" + refs(repo.base, repo.head) + "}}", 0);
    task.run(claim(good));
    assertThat(db.jdbc.sql("SELECT item || ' ' || status FROM collection_coverage ORDER BY item")
        .query(String.class).list()).containsExactly("GIT_DIFF:" + failed + " UNAVAILABLE",
        "GIT_DIFF:" + objects + " COLLECTED");
    // the same MR fails again with a newer revision: its own row is updated in place
    long again = addRevision(db.count("SELECT source_object_id FROM source_object_version WHERE id = ?", bad), 2,
        "{\"changes\":{\"diff_refs\":" + refs(repo.base, "e".repeat(40)) + "}}", 0);
    task.run(claim(again));
    assertThat(db.count("SELECT COUNT(*) FROM collection_coverage")).isEqualTo(2);
  }

  @Test
  void fallsBackToTheMergeRequestRefs() {
    long v = version("{\"changes\":null,\"merge_request\":{\"diff_refs\":" + refs(repo.base, repo.head) + "}}", 0);
    task.run(claim(v));
    assertThat(state(v)).isEqualTo("SUCCEEDED");
    assertThat(coverage()).isEqualTo("COLLECTED");
  }

  @Test
  void withoutCommitIdsNothingIsFetchedOrInvented() {
    long v = version("{\"changes\":null,\"merge_request\":{}}", 0);
    task.run(claim(v));
    assertThat(error(v)).isEqualTo("invalid commit id");
    assertThat(revisions()).isEqualTo(1);
    assertThat(coverage()).isEqualTo("UNAVAILABLE");
  }

  @Test
  void completeOrSupersededVersionsAreSkipped() {
    String payload = "{\"changes\":{\"diff_refs\":" + refs(repo.base, repo.head) + "}}";
    long complete = version(payload, 1);
    task.run(claim(complete));
    assertThat(state(complete)).isEqualTo("SUCCEEDED");

    long noDiff = version("{}", null); // an object without a diff
    task.run(claim(noDiff));
    assertThat(state(noDiff)).isEqualTo("SUCCEEDED");

    long truncated = version(payload, 0);
    long objectId = db.count("SELECT source_object_id FROM source_object_version WHERE id = ?", truncated);
    addRevision(objectId, 2, payload + " ", 0);
    task.run(claim(truncated));
    assertThat(state(truncated)).isEqualTo("SUCCEEDED");
    assertThat(revisions()).isEqualTo(4);
    assertThat(db.count("SELECT COUNT(*) FROM collection_coverage")).isZero();
  }

  @Test
  void aNoLongerConfiguredEndpointFailsTheTask() {
    long v = version("{\"changes\":{\"diff_refs\":" + refs(repo.base, repo.head) + "}}", 0);
    db.jdbc.sql("UPDATE source_endpoint SET enabled = 0").update();
    task.run(claim(v));
    assertThat(state(v)).isEqualTo("FAILED_TERMINAL");
    assertThat(error(v)).isEqualTo("NOT_CONFIGURED 0");
    assertThat(revisions()).isEqualTo(1);
  }

  @Test
  void fetchesFromTheEndpointRemoteWithItsToken() {
    String[] seen = new String[2];
    GitDiffFetcher recording = new GitDiffFetcher(mock(AuditService.class), tmp.resolve("c"), Duration.ofSeconds(1), 1, 1,
        Duration.ofHours(1), "file", Clock.systemUTC()) {
      @Override
      String diff(String remote, String token, String base, String head) {
        seen[0] = remote;
        seen[1] = token;
        return "D";
      }
    };
    GitFetchDiffTask recorded = new GitFetchDiffTask(db.endpoints(d -> { }), recording, db.ds,
        new DataSourceTransactionManager(db.ds), engine, db.clock);
    long v = version("{\"changes\":{\"diff_refs\":" + refs(repo.base, repo.head) + "}}", 0);
    recorded.submit(v);
    recorded.run(engine.claimNext("w1", Duration.ofMinutes(5)).orElseThrow());
    assertThat(seen).containsExactly(repo.baseUrl() + "/g/p4.git", GitLabStub.TOKEN);
  }

  @Test
  void typeIsRegistered() {
    assertThat(task.taskType()).isEqualTo("GIT_FETCH_DIFF");
  }

  @Test
  void theGitDiffReplacesTheApiDiffOfTheFilesItCoversAndNothingElse() {
    String files = "[{\"new_path\":\"a.txt\",\"diff\":\"API\"},{\"new_path\":\"other.txt\",\"diff\":\"KEEP\"},"
        + "\"not-an-object\"]";
    long v = version("{\"changes\":{\"overflow\":true,\"diff_refs\":" + refs(repo.base, repo.head)
        + ",\"changes\":" + files + "}}", 0);
    task.run(claim(v));
    JsonNode stored = GitLabStub.json(db.jdbc.sql("SELECT payload_json FROM source_object_version WHERE revision = 2")
        .query(String.class).single());
    assertThat(stored.path("changes").path("changes").get(0).has("diff")).isFalse();
    assertThat(stored.path("changes").path("changes").get(1).path("diff").asString()).isEqualTo("KEEP");
    assertThat(stored.path("git_diff").asString()).contains("+two");
    assertThat(coverage()).isEqualTo("COLLECTED");
  }

  @Test
  void anOversizedRevisionIsCappedFlaggedAndCoverageSaysTruncated() {
    GitFetchDiffTask small = new GitFetchDiffTask(db.endpoints(d -> { }), fetcher, db.ds,
        new DataSourceTransactionManager(db.ds), engine, db.clock, RevisionPayload.MIN_CAP);
    long v = version("{\"changes\":{\"diff_refs\":" + refs(repo.base, repo.head) + "},\"discussions\":[\""
        + "y".repeat(3000) + "\"]}", 0);
    small.submit(v);
    small.run(engine.claimNext("w1", Duration.ofMinutes(5)).orElseThrow());
    assertThat(db.jdbc.sql("SELECT diff_complete || ':' || diff_incomplete_reason FROM source_object_version "
        + "WHERE revision = 2").query(String.class).single()).isEqualTo("0:" + RevisionPayload.CAPPED_REASON);
    String stored = db.jdbc.sql("SELECT payload_json FROM source_object_version WHERE revision = 2")
        .query(String.class).single();
    assertThat(stored.length()).isLessThanOrEqualTo(RevisionPayload.MIN_CAP);
    assertThat(stored).doesNotContain("git_diff", "yyyy");
    assertThat(db.jdbc.sql("SELECT content_fingerprint FROM source_object_version WHERE revision = 2")
        .query(String.class).single()).isEqualTo(GitLabCollector.digest("SHA-256", stored));
    assertThat(coverage()).isEqualTo("TRUNCATED");
  }

  @Test
  void aCapBelowTheMinimumIsRejected() {
    assertThatThrownBy(() -> new GitFetchDiffTask(null, null, db.ds, new DataSourceTransactionManager(db.ds), engine,
        db.clock, RevisionPayload.MIN_CAP - 1)).isInstanceOf(IllegalArgumentException.class);
  }
}
