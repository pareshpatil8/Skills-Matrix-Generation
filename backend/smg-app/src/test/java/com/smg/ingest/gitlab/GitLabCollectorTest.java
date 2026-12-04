package com.smg.ingest.gitlab;

import static com.smg.ingest.gitlab.GitLabStub.array;
import static com.smg.ingest.gitlab.GitLabStub.first;
import static com.smg.ingest.gitlab.GitLabStub.fixture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.smg.assessment.TestRuns;
import com.smg.audit.AuditService;
import com.smg.ingest.gitlab.GitLabCollector.Window;
import com.smg.ingest.gitlab.GitLabStub.Reply;
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class GitLabCollectorTest {
  static final String MR = "/projects/4/merge_requests";
  static final String MR1 = MR + "/1";
  static final String COMMITS = "/projects/4/repository/commits";
  static final String PIPELINES = "/projects/4/pipelines";
  static final Instant AS_OF = Instant.parse("2026-06-01T00:00:00Z");

  final GitLabStub stub = GitLabClientTest.stub();
  final IngestDb db = new IngestDb(stub.base());

  {
    for (long run : new long[] {1, 2}) {
      TestRuns.create(db.jdbc, run);
    }
  }
  final DataSourceTransactionManager txm = new DataSourceTransactionManager(db.ds);
  final TaskEngine engine = EngineFixture.engine(db.ds, db.clock);
  final JobService jobs = new JobService(db.ds, txm, engine, mock(AuditService.class));
  final GitFetchDiffTask gitFetch = new GitFetchDiffTask(db.endpoints(d -> { }), null, db.ds, txm, engine, db.clock);
  final GitLabCollector collector = new GitLabCollector(db.endpoints(d -> { }), db.ds, txm, engine, jobs, gitFetch,
      Duration.ofMinutes(10), db.clock);
  final long projectId = project(4, "ACTIVE");

  @AfterEach
  void stop() {
    stub.close();
    db.close();
  }

  long project(long gitlabId, String status) {
    db.jdbc.sql("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
        + "VALUES (?, ?, ?, ?)").params(db.endpointId, gitlabId, "g/p" + gitlabId, status).update();
    return db.count("SELECT id FROM gitlab_project WHERE gitlab_project_id = ?", gitlabId);
  }

  static ObjectNode mr(long id, String updatedAt) {
    return first("mr-list.json").put("id", id).put("iid", 1).put("updated_at", updatedAt);
  }

  GitLabStub standard() {
    return stub.ok(MR, array(mr(101, "2026-05-02T00:00:00Z")))
        .ok(MR1 + "/commits", fixture("mr-commits.json"))
        .ok(MR1 + "/changes", fixture("mr-changes.json"))
        .ok(MR1 + "/discussions", fixture("mr-discussions.json"))
        .ok(MR1 + "/approvals", fixture("mr-approvals-ce.json"))
        .ok(COMMITS, fixture("commits-list.json"))
        .ok(PIPELINES, fixture("pipelines-list.json"))
        .ok(PIPELINES + "/47", fixture("pipeline-single.json"))
        .ok(PIPELINES + "/48", fixture("pipeline-single.json"))
        .ok(PIPELINES + "/47/jobs", fixture("pipeline-jobs.json"))
        .ok(PIPELINES + "/48/jobs", fixture("pipeline-jobs.json"));
  }

  long run(Window window, Instant asOf) {
    long taskId = collector.submit(1, projectId, window, asOf);
    claimAndRun(Duration.ofMinutes(5));
    return taskId;
  }

  void claimAndRun(Duration leaseFor) {
    Lease lease = engine.claimNext("w1", leaseFor).orElseThrow();
    while (lease.taskType().equals(GitFetchDiffTask.TASK_TYPE)) { // handled in GitFetchDiffTaskTest
      engine.start(lease);
      engine.beginValidation(lease);
      engine.complete(lease, "{}");
      lease = engine.claimNext("w1", leaseFor).orElseThrow();
    }
    collector.run(lease);
  }

  String state(long taskId) {
    return db.jdbc.sql("SELECT state FROM analysis_task WHERE id = ?").param(taskId).query(String.class).single();
  }

  long versions(String type) {
    return db.count("SELECT COUNT(*) FROM source_object_version v JOIN source_object o ON o.id = v.source_object_id "
        + "WHERE o.object_type = ?", type);
  }

  Instant watermark(String type) {
    return cursorTime("last_successful_value", type);
  }

  Instant cursorTime(String column, String type) {
    OffsetDateTime t = db.jdbc.sql("SELECT " + column + " FROM source_sync_cursor WHERE cursor_type = ?").param(type)
        .query((rs, n) -> java.util.Optional.ofNullable(rs.getObject(1, OffsetDateTime.class))).single().orElse(null);
    return t == null ? null : t.toInstant();
  }

  String coverage(String item) {
    return db.jdbc.sql("SELECT status FROM collection_coverage WHERE project_id = ? AND item = ?")
        .params(projectId, item).query(String.class).single();
  }

  String mrVersion(String columns) {
    return db.jdbc.sql("SELECT " + columns + " FROM source_object_version v JOIN source_object o "
        + "ON o.id = v.source_object_id WHERE o.object_type = 'MERGE_REQUEST' ORDER BY v.revision DESC")
        .query(String.class).list().get(0);
  }

  @Test
  void baselineThenUnchangedDeltaThenChangedContent() {
    standard();
    long t1 = run(Window.ALL, AS_OF);
    assertThat(state(t1)).isEqualTo("SUCCEEDED");
    assertThat(versions("MERGE_REQUEST")).isEqualTo(1);
    assertThat(versions("COMMIT")).isEqualTo(2);
    assertThat(versions("PIPELINE")).isEqualTo(2);
    assertThat(mrVersion("v.revision || ':' || v.diff_complete || ':' || COALESCE(v.diff_incomplete_reason, '-')"))
        .isEqualTo("1:1:-");
    assertThat(mrVersion("v.payload_json")).contains("\"merge_request\":{", "\"commits\":[", "\"changes\":{",
        "\"discussions\":[", "\"approvals\":{");
    assertThat(db.count("SELECT COUNT(*) FROM source_object WHERE external_id = '4:ed899a2f4b50b4370feeea94676502b42383c746' "
        + "AND object_type = 'COMMIT'")).isEqualTo(1);
    assertThat(db.count("SELECT COUNT(*) FROM source_object_version v JOIN source_object o ON o.id = v.source_object_id "
        + "WHERE o.object_type <> 'MERGE_REQUEST' AND v.diff_complete IS NULL")).isEqualTo(4);
    assertThat(db.jdbc.sql("SELECT payload_json FROM source_object_version v JOIN source_object o "
        + "ON o.id = v.source_object_id WHERE o.external_id = '47'").query(String.class).single())
        .contains("\"pipeline\"", "\"jobs\":[", "\"user\":{\"id\":1,");
    assertThat(watermark("MERGE_REQUEST")).isEqualTo(Instant.parse("2026-05-02T00:00:00Z"));
    assertThat(watermark("COMMIT")).isEqualTo(Instant.parse("2021-09-20T11:50:22.001Z"));
    assertThat(watermark("PIPELINE")).isEqualTo(Instant.parse("2016-08-12T10:09:56.223Z"));
    assertThat(cursorTime("overlap_boundary", "MERGE_REQUEST")).isNull();
    assertThat(stub.calls(MR)).containsExactly("/api/v4/projects/4" + GitLabCollector.Family.MERGE_REQUEST.list);
    for (String item : List.of("MERGE_REQUEST", "MR_COMMITS", "MR_CHANGES", "MR_DISCUSSIONS", "MR_APPROVALS", "COMMIT",
        "PIPELINE", "PIPELINE_DETAIL", "PIPELINE_JOBS")) {
      assertThat(coverage(item)).as(item).isEqualTo("COLLECTED");
    }
    assertThat(db.count("SELECT COUNT(*) FROM collection_batch")).isEqualTo(3);

    long t2 = run(Window.ALL, AS_OF.plusSeconds(3600));
    assertThat(t2).isNotEqualTo(t1);
    assertThat(state(t2)).isEqualTo("SUCCEEDED");
    assertThat(versions("MERGE_REQUEST")).isEqualTo(1);
    assertThat(versions("COMMIT")).isEqualTo(2);
    assertThat(versions("PIPELINE")).isEqualTo(2); // unchanged single payload: no new version
    assertThat(stub.calls(MR).get(1)).endsWith("&updated_after=2026-05-01T23:50:00Z");
    assertThat(stub.calls(COMMITS).get(1)).endsWith("&since=2021-09-20T11:40:22.001Z");
    assertThat(stub.calls(PIPELINES).get(1)).endsWith("&updated_after=2016-08-12T09:59:56.223Z");
    assertThat(cursorTime("overlap_boundary", "MERGE_REQUEST")).isEqualTo(Instant.parse("2026-05-01T23:50:00Z"));
    assertThat(db.count("SELECT COUNT(*) FROM collection_batch")).isEqualTo(6);

    stub.ok(MR1 + "/discussions", "[]");
    run(Window.ALL, AS_OF.plusSeconds(7200));
    assertThat(versions("MERGE_REQUEST")).isEqualTo(2);
    assertThat(mrVersion("v.revision")).isEqualTo("2");
    assertThat(versions("COMMIT")).isEqualTo(2);
  }

  @Test
  void sameAsOfSharesTheTask() {
    long a = collector.submit(1, projectId, Window.ALL, AS_OF);
    long b = collector.submit(2, projectId, Window.ALL, AS_OF.plusMillis(1));
    assertThat(b).isEqualTo(a);
    assertThat(collector.submit(1, projectId, new Window(Instant.parse("2020-01-01T00:00:00Z")), AS_OF)).isNotEqualTo(a);
    assertThat(db.jdbc.sql("SELECT compatibility_fingerprint FROM analysis_task ORDER BY id").query(String.class).list())
        .containsExactly("gitlab:" + db.endpointId + ":" + projectId + ":all:" + AS_OF.getEpochSecond(),
            "gitlab:" + db.endpointId + ":" + projectId + ":1577836800:" + AS_OF.getEpochSecond());
  }

  @Test
  void baselineWindowBoundsTheFirstRequests() {
    standard();
    run(Window.months(6, db.clock), AS_OF);
    assertThat(stub.calls(MR).get(0)).endsWith("&updated_after=2025-12-01T00:00:00Z");
    assertThat(stub.calls(COMMITS).get(0)).endsWith("&since=2025-12-01T00:00:00Z");
    assertThat(Window.months(12, db.clock).from()).isEqualTo(Instant.parse("2025-06-01T00:00:00Z"));
    assertThat(Window.months(24, db.clock).from()).isEqualTo(Instant.parse("2024-06-01T00:00:00Z"));
    for (int bad : new int[] {0, 7, 36}) {
      assertThatThrownBy(() -> Window.months(bad, db.clock)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void truncatedDiffsAreFlagged() {
    ObjectNode base = (ObjectNode) GitLabStub.json(fixture("mr-changes.json"));
    ObjectNode tooLarge = base.deepCopy();
    ((ObjectNode) tooLarge.get("changes").get(0)).put("too_large", true);
    ObjectNode collapsed = base.deepCopy();
    ((ObjectNode) collapsed.get("changes").get(0)).put("collapsed", true);
    ObjectNode overflowOnly = base.deepCopy().put("overflow", true);
    standard();
    int asOf = 0;
    for (String changes : List.of(fixture("mr-changes-overflow.json"), tooLarge.toString(), collapsed.toString(),
        overflowOnly.toString())) {
      stub.ok(MR1 + "/changes", changes);
      run(Window.ALL, AS_OF.plusSeconds(++asOf));
      assertThat(mrVersion("v.diff_complete || ':' || v.diff_incomplete_reason"))
          .isEqualTo("0:truncated by GitLab diff limits");
      assertThat(coverage("MR_CHANGES")).isEqualTo("TRUNCATED");
    }
    // one GIT_FETCH_DIFF task per truncated version, none for the same version twice
    assertThat(db.count("SELECT COUNT(*) FROM analysis_task WHERE task_type = 'GIT_FETCH_DIFF'")).isEqualTo(4);
    assertThat(db.count("SELECT COUNT(*) FROM analysis_task t JOIN source_object_version v "
        + "ON t.compatibility_fingerprint = 'gitfetch:' || v.id WHERE v.diff_complete = 0")).isEqualTo(4);
    gitFetch.submit(db.count("SELECT MAX(id) FROM source_object_version"));
    assertThat(db.count("SELECT COUNT(*) FROM analysis_task WHERE task_type = 'GIT_FETCH_DIFF'")).isEqualTo(4);
  }

  @Test
  void deniedDataBecomesCoverageNotFailure() {
    standard().on(MR1 + "/approvals", new Reply(403, Map.of(), ""))
        .on(MR1 + "/changes", new Reply(404, Map.of(), ""))
        .on(COMMITS, new Reply(404, Map.of(), ""))
        .on(PIPELINES + "/47/jobs", new Reply(403, Map.of(), ""))
        .on(PIPELINES + "/48", new Reply(404, Map.of(), ""));
    long t1 = run(Window.ALL, AS_OF);
    assertThat(state(t1)).isEqualTo("SUCCEEDED");
    assertThat(mrVersion("v.diff_complete || ':' || v.diff_incomplete_reason")).isEqualTo("0:changes unavailable");
    assertThat(mrVersion("v.payload_json")).contains("\"approvals\":null", "\"changes\":null");
    assertThat(db.count("SELECT COUNT(*) FROM analysis_task WHERE task_type = 'GIT_FETCH_DIFF'")).isZero();
    assertThat(coverage("MR_APPROVALS")).isEqualTo("FORBIDDEN");
    assertThat(coverage("MR_CHANGES")).isEqualTo("UNAVAILABLE");
    assertThat(coverage("COMMIT")).isEqualTo("UNAVAILABLE");
    assertThat(coverage("PIPELINE_JOBS")).isEqualTo("FORBIDDEN");
    assertThat(coverage("PIPELINE")).isEqualTo("COLLECTED");
    assertThat(coverage("PIPELINE_DETAIL")).isEqualTo("UNAVAILABLE");
    assertThat(versions("PIPELINE")).isEqualTo(2); // the list item is kept when the single read is denied
    assertThat(db.jdbc.sql("SELECT payload_json FROM source_object_version v JOIN source_object o "
        + "ON o.id = v.source_object_id WHERE o.external_id = '48'").query(String.class).single())
        .contains("\"updated_at\":\"2016-08-12T10:09:56.223Z\"},\"jobs\"");
    assertThat(watermark("COMMIT")).isNull();
    assertThat(versions("COMMIT")).isEqualTo(2); // the merged MR's commits are still stored

    standard();
    run(Window.ALL, AS_OF.plusSeconds(1));
    assertThat(coverage("MR_APPROVALS")).isEqualTo("COLLECTED");
    assertThat(coverage("COMMIT")).isEqualTo("COLLECTED");
  }

  static String commit(String sha) {
    return "{\"id\":\"" + sha + "\",\"created_at\":\"2012-01-01T00:00:00Z\",\"author_email\":\"ann@x.io\"}";
  }

  @Test
  void aNonSquashMergeStoresItsCommitsDatedBeforeTheWatermarkButASquashOrOpenMrDoesNot() {
    standard();
    run(Window.ALL, AS_OF);
    Instant mark = watermark("COMMIT");
    stub.ok(COMMITS, "[]") // the since-filtered branch listing never returns commits older than the watermark
        .ok(MR, array(mr(201, "2026-05-10T00:00:00Z").put("iid", 2),
            mr(202, "2026-05-10T00:00:00Z").put("iid", 3).put("squash", true),
            mr(203, "2026-05-10T00:00:00Z").put("iid", 4).put("state", "opened")))
        .ok(MR + "/2/commits", "[" + commit("old1") + "," + commit("ed899a2f4b50b4370feeea94676502b42383c746") + "]")
        .ok(MR + "/3/commits", "[" + commit("old2") + "]")
        .ok(MR + "/4/commits", "[" + commit("old3") + "]");
    run(Window.ALL, AS_OF.plusSeconds(60));
    assertThat(db.jdbc.sql("SELECT o.external_id || ' ' || v.event_time FROM source_object o JOIN source_object_version v "
        + "ON v.source_object_id = o.id WHERE o.object_type = 'COMMIT' AND o.external_id LIKE '4:old%'").query(String.class)
        .list()).hasSize(1).allMatch(r -> r.startsWith("4:old1 2012-01-01"));
    assertThat(versions("COMMIT")).isEqualTo(3); // a SHA already stored gets no second revision
    assertThat(watermark("COMMIT")).isEqualTo(mark);
  }

  @Test
  void deniedLaterPageKeepsWatermarkAndWorstCoverage() {
    standard().on(MR,
        new Reply(200, Map.of("X-Next-Page", "2"), array(mr(101, "2026-05-03T00:00:00Z"))),
        new Reply(200, Map.of("X-Next-Page", "3"), array(mr(102, "2026-05-02T00:00:00Z"))),
        new Reply(403, Map.of(), ""))
        .on(MR1 + "/approvals", new Reply(403, Map.of(), ""), new Reply(200, Map.of(), fixture("mr-approvals-ce.json")));
    long t = run(Window.ALL, AS_OF);
    assertThat(state(t)).isEqualTo("SUCCEEDED");
    assertThat(versions("MERGE_REQUEST")).isEqualTo(2);
    assertThat(watermark("MERGE_REQUEST")).isNull();
    assertThat(coverage("MERGE_REQUEST")).isEqualTo("FORBIDDEN");
    assertThat(coverage("MR_APPROVALS")).isEqualTo("FORBIDDEN");
    assertThat(watermark("COMMIT")).isNotNull();
  }

  @Test
  void midPageFailureDoesNotMoveTheCursorAndTheRetryResumesFromTheCheckpoint() {
    standard().on(MR,
        new Reply(200, Map.of("X-Next-Page", "2"), array(mr(101, "2026-05-03T00:00:00Z"))),
        new Reply(500, Map.of(), ""),
        new Reply(200, Map.of(), array(mr(102, "2026-04-01T00:00:00Z"))));
    long t = run(Window.ALL, AS_OF);
    assertThat(state(t)).isEqualTo("RETRY_WAIT");
    assertThat(versions("MERGE_REQUEST")).isEqualTo(1);
    assertThat(watermark("MERGE_REQUEST")).isNull();
    assertThat(cursorTime("overlap_boundary", "MERGE_REQUEST")).isNull();
    assertThat(db.jdbc.sql("SELECT checkpoint_json FROM analysis_task").query(String.class).single())
        .contains("page=2", "\"max\":\"2026-05-03T00:00Z\"");

    db.clock.advance(Duration.ofSeconds(11));
    claimAndRun(Duration.ofMinutes(5));
    assertThat(state(t)).isEqualTo("SUCCEEDED");
    List<String> calls = stub.calls(MR);
    assertThat(calls).hasSize(3);
    assertThat(calls.get(2)).isEqualTo(calls.get(1)).endsWith("&page=2");
    assertThat(versions("MERGE_REQUEST")).isEqualTo(2);
    assertThat(watermark("MERGE_REQUEST")).isEqualTo(Instant.parse("2026-05-03T00:00:00Z"));
  }

  @Test
  void retryAfterAFinishedFamilyStartsAtTheNextFamily() {
    standard().on(COMMITS, new Reply(503, Map.of(), ""), new Reply(200, Map.of(), fixture("commits-list.json")));
    long t = run(Window.ALL, AS_OF);
    assertThat(state(t)).isEqualTo("RETRY_WAIT");
    assertThat(db.jdbc.sql("SELECT checkpoint_json FROM analysis_task").query(String.class).single())
        .isEqualTo("{\"family\":1}");
    db.clock.advance(Duration.ofSeconds(11));
    claimAndRun(Duration.ofMinutes(5));
    assertThat(state(t)).isEqualTo("SUCCEEDED");
    assertThat(stub.calls(MR)).hasSize(1);
    assertThat(versions("COMMIT")).isEqualTo(2);
  }

  @Test
  void heartbeatsKeepLongCollectionsLeased() {
    Runnable slow = () -> db.clock.advance(Duration.ofSeconds(40));
    standard().on(COMMITS,
        new Reply(200, Map.of("X-Next-Page", "2"), array(GitLabStub.json(fixture("commits-list.json")).get(0)), slow),
        new Reply(200, Map.of("X-Next-Page", "3"), array(GitLabStub.json(fixture("commits-list.json")).get(1)), slow),
        new Reply(200, Map.of(), "[]", slow)).ok(PIPELINES, "[]");
    long t = collector.submit(1, projectId, Window.ALL, AS_OF);
    claimAndRun(Duration.ofSeconds(60));
    assertThat(state(t)).isEqualTo("SUCCEEDED");
    assertThat(versions("COMMIT")).isEqualTo(2);
    assertThat(watermark("PIPELINE")).isNull(); // complete but empty listing
  }

  @Test
  void configurationAndContentErrorsFailTerminally() {
    standard().ok(MR, array(mr(101, "2026-05-02T00:00:00Z").put("updated_at", "")));
    long t = run(Window.ALL, AS_OF);
    assertThat(state(t)).isEqualTo("FAILED_TERMINAL");
    assertThat(db.jdbc.sql("SELECT last_error FROM analysis_task").query(String.class).single()).isEqualTo("BAD_RESPONSE 200");
    assertThat(versions("MERGE_REQUEST")).isZero();

    db.jdbc.sql("UPDATE source_endpoint SET enabled = 0").update();
    long t2 = run(Window.ALL, AS_OF.plusSeconds(1));
    assertThat(state(t2)).isEqualTo("FAILED_TERMINAL");
  }

  @Test
  void invalidInputsAreRejected() {
    long excluded = project(5, "EXCLUDED");
    assertThatThrownBy(() -> collector.submit(1, excluded, Window.ALL, AS_OF)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> collector.submit(1, 999, Window.ALL, AS_OF)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new GitLabCollector(null, db.ds, txm, engine, jobs, gitFetch, Duration.ofSeconds(-1), db.clock))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(new GitLabCollector(null, db.ds, txm, engine, jobs, gitFetch, Duration.ZERO, db.clock)).isNotNull();
    assertThatThrownBy(() -> GitLabCollector.digest("NOPE-256", "x")).isInstanceOf(IllegalStateException.class);
    assertThat(GitLabCollector.digest("SHA-256", "abc"))
        .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
  }

  /** The MR with a large description-like field and a big API diff, so each revision is far bigger than the cap. */
  String bigChanges(int revision) {
    ObjectNode changes = (ObjectNode) GitLabStub.json(fixture("mr-changes.json"));
    ((ObjectNode) changes.get("changes").get(0)).put("diff", "@@ -1 +1 @@\n+" + "x".repeat(20_000) + revision);
    return changes.toString();
  }

  GitLabCollector capped(int cap) {
    return new GitLabCollector(db.endpoints(d -> { }), db.ds, txm, engine, jobs, gitFetch, Duration.ofMinutes(10),
        db.clock, cap);
  }

  @Test
  void revisionsOfALargeMrStayUnderTheCapAndAreFlagged() {
    int cap = 4096;
    int revisions = 5;
    GitLabCollector small = capped(cap);
    standard();
    for (int r = 1; r <= revisions; r++) {
      stub.ok(MR1 + "/changes", bigChanges(r));
      long task = small.submit(1, projectId, Window.ALL, AS_OF.plusSeconds(r * 3600L));
      small.run(engine.claimNext("w1", Duration.ofMinutes(5)).orElseThrow());
      assertThat(state(task)).isEqualTo("SUCCEEDED");
    }
    assertThat(versions("MERGE_REQUEST")).isEqualTo(revisions);
    assertThat(db.count("SELECT MAX(LENGTH(v.payload_json)) FROM source_object_version v JOIN source_object o "
        + "ON o.id = v.source_object_id WHERE o.object_type = 'MERGE_REQUEST'")).isLessThanOrEqualTo(cap);
    assertThat(db.count("SELECT SUM(LENGTH(v.payload_json)) FROM source_object_version v JOIN source_object o "
        + "ON o.id = v.source_object_id WHERE o.object_type = 'MERGE_REQUEST'")).isLessThan((long) revisions * cap);
    assertThat(db.count("SELECT COUNT(*) FROM source_object_version v JOIN source_object o ON o.id = v.source_object_id "
        + "WHERE o.object_type = 'MERGE_REQUEST' AND v.diff_complete = 0 AND v.diff_incomplete_reason = ?",
        RevisionPayload.CAPPED_REASON)).isEqualTo(revisions);
    assertThat(coverage("MR_CHANGES")).isEqualTo("TRUNCATED");
    // the cap is not a GitLab truncation: no git fetch task is queued for it
    assertThat(db.count("SELECT COUNT(*) FROM analysis_task WHERE task_type = 'GIT_FETCH_DIFF'")).isZero();
  }

  @Test
  void fingerprintsStayOverTheFullContentWhateverTheCap() {
    standard();
    run(Window.ALL, AS_OF);
    String standardFingerprint = mrVersion("v.content_fingerprint");
    String standardPayload = mrVersion("v.payload_json");
    assertThat(standardPayload).doesNotContain("\"description\"");
    GitLabCollector tiny = capped(RevisionPayload.MIN_CAP);
    // same content, a different cap and an unchanged MR: no new revision, so change detection is unchanged
    long task = tiny.submit(1, projectId, Window.ALL, AS_OF.plusSeconds(3600));
    tiny.run(engine.claimNext("w1", Duration.ofMinutes(5)).orElseThrow());
    assertThat(state(task)).isEqualTo("SUCCEEDED");
    assertThat(versions("MERGE_REQUEST")).isEqualTo(1);
    assertThat(mrVersion("v.content_fingerprint")).isEqualTo(standardFingerprint);
    // and it is the digest of the full collected content, not of the stored subset
    ObjectNode full = JSON_FULL();
    assertThat(standardFingerprint).isEqualTo(GitLabCollector.digest("SHA-256", full.toString()))
        .isNotEqualTo(GitLabCollector.digest("SHA-256", standardPayload));
  }

  /** The payload the collector builds for the standard fixtures. */
  ObjectNode JSON_FULL() {
    ObjectNode payload = GitLabStub.JSON.createObjectNode();
    payload.set("merge_request", mr(101, "2026-05-02T00:00:00Z"));
    payload.set("commits", GitLabStub.json(fixture("mr-commits.json")));
    payload.set("changes", GitLabStub.json(fixture("mr-changes.json")));
    payload.set("discussions", GitLabStub.json(fixture("mr-discussions.json")));
    payload.set("approvals", GitLabStub.json(fixture("mr-approvals-ce.json")));
    return payload;
  }

  @Test
  void aTrimmedRevisionKeepsEverythingTheReadersUse() {
    standard();
    run(Window.ALL, AS_OF);
    JsonNode stored = GitLabStub.json(mrVersion("v.payload_json"));
    JsonNode full = JSON_FULL();
    assertThat(stored.path("merge_request").path("iid")).isEqualTo(full.path("merge_request").path("iid"));
    assertThat(stored.path("merge_request").path("author")).isEqualTo(full.path("merge_request").path("author"));
    assertThat(stored.path("commits")).hasSize(full.path("commits").size());
    assertThat(stored.path("commits").get(0).path("id")).isEqualTo(full.path("commits").get(0).path("id"));
    assertThat(stored.path("changes").path("changes")).isEqualTo(RevisionPayload.slim(full).path("changes")
        .path("changes"));
    assertThat(stored.path("changes").path("changes").get(0).path("diff"))
        .isEqualTo(full.path("changes").path("changes").get(0).path("diff"));
    assertThat(stored.path("discussions")).hasSize(full.path("discussions").size());
    assertThat(stored.path("approvals").path("approved_by"))
        .hasSize(full.path("approvals").path("approved_by").size());
    assertThat(mrVersion("v.payload_json").length()).isLessThan(full.toString().length());
  }

  @Test
  void aCapBelowTheMinimumIsRejected() {
    assertThatThrownBy(() -> capped(RevisionPayload.MIN_CAP - 1)).isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("max-revision-payload-bytes");
  }

  @Test
  void aGitLabTruncationKeepsItsReasonEvenWhenTheCapAlsoCuts() {
    standard();
    stub.ok(MR1 + "/changes", fixture("mr-changes-overflow.json"));
    GitLabCollector small = capped(RevisionPayload.MIN_CAP);
    stub.ok(MR1 + "/discussions", "[\"" + "z".repeat(5000) + "\"]");
    long task = small.submit(1, projectId, Window.ALL, AS_OF);
    small.run(engine.claimNext("w1", Duration.ofMinutes(5)).orElseThrow());
    assertThat(state(task)).isEqualTo("SUCCEEDED");
    assertThat(mrVersion("v.diff_complete || ':' || v.diff_incomplete_reason"))
        .isEqualTo("0:truncated by GitLab diff limits");
    assertThat(mrVersion("v.payload_json")).doesNotContain("zzzz");
  }

  @Test
  void diffsIsTheFirstChoiceAndPagedAndChangesIsNotCalled() {
    String page2 = MR1 + "/diffs";
    standard().on(page2,
        new Reply(200, Map.of("X-Next-Page", "2"), fixture("majors/19/mr-diffs.json")),
        new Reply(200, Map.of(), "[{\"new_path\":\"c.txt\",\"old_path\":\"c.txt\",\"diff\":\"@@ -1 +1 @@\\n+c\"}]"));
    assertThat(state(run(Window.ALL, AS_OF))).isEqualTo("SUCCEEDED");
    assertThat(stub.calls(page2)).hasSize(2);
    assertThat(stub.calls(page2).get(0)).endsWith("?per_page=100");
    assertThat(stub.calls(MR1 + "/changes")).isEmpty();
    JsonNode files = GitLabStub.json(mrVersion("v.payload_json")).path("changes").path("changes");
    assertThat(files).hasSize(3);
    assertThat(files.get(2).path("new_path").asString()).isEqualTo("c.txt");
    assertThat(mrVersion("v.diff_complete")).isEqualTo("1");
    assertThat(coverage("MR_CHANGES")).isEqualTo("COLLECTED");
  }

  @Test
  void changesIsOnlyAFallbackOn404() {
    standard().on(MR1 + "/diffs", new Reply(500, Map.of(), ""));
    long t = run(Window.ALL, AS_OF);
    assertThat(state(t)).isEqualTo("RETRY_WAIT");
    assertThat(stub.calls(MR1 + "/changes")).isEmpty();
  }

  @Test
  void truncatedDiffsBringTheDiffRefsOfTheSingleMr() {
    ObjectNode files = (ObjectNode) GitLabStub.json(fixture("majors/19/mr-diffs.json")).get(0);
    files.put("too_large", true);
    ObjectNode single = (ObjectNode) GitLabStub.json(fixture("mr-single.json"));
    standard().ok(MR1 + "/diffs", array(files)).ok(MR1, single.toString());
    run(Window.ALL, AS_OF);
    JsonNode stored = GitLabStub.json(mrVersion("v.payload_json"));
    assertThat(stored.path("changes").path("diff_refs")).isEqualTo(single.path("diff_refs"));
    assertThat(mrVersion("v.diff_complete")).isEqualTo("0");
    // a denied single read only leaves the refs out
    stub.on(MR1, new Reply(404, Map.of(), ""));
    run(Window.ALL, AS_OF.plusSeconds(1));
    assertThat(mrVersion("v.diff_complete")).isEqualTo("0");
    // an MR without refs is left as it is
    stub.ok(MR1 + "/diffs", array(files)).ok(MR1, "{}");
    run(Window.ALL, AS_OF.plusSeconds(2));
    assertThat(coverage("MR_CHANGES")).isEqualTo("TRUNCATED");
    // a /changes response that already has refs keeps them, with no extra read of the MR
    ObjectNode changes = ((ObjectNode) GitLabStub.json(fixture("mr-changes-overflow.json")));
    changes.putObject("diff_refs").put("base_sha", "b").put("head_sha", "h");
    stub.on(MR1 + "/diffs", new Reply(404, Map.of(), "")).ok(MR1 + "/changes", changes.toString());
    int before = stub.calls(MR1).size();
    run(Window.ALL, AS_OF.plusSeconds(3));
    assertThat(stub.calls(MR1)).hasSize(before);
    assertThat(GitLabStub.json(mrVersion("v.payload_json")).path("changes").path("diff_refs").path("head_sha").asString())
        .isEqualTo("h");
  }

  @Test
  void anUnsupportedGitLabFailsTheRunBeforeAnyRead() {
    standard().ok("/version", "{\"version\":\"15.11.13-ee\"}");
    long t = run(Window.ALL, AS_OF);
    assertThat(state(t)).isEqualTo("FAILED_TERMINAL");
    assertThat(db.jdbc.sql("SELECT last_error FROM analysis_task").query(String.class).single())
        .isEqualTo("UNSUPPORTED_VERSION 200: GitLab is older than the supported major 16");
    assertThat(stub.calls(MR)).isEmpty();
  }

  @Test
  void aNewerGitLabStillCollects() {
    standard().ok("/version", "{\"version\":\"21.0.0\"}");
    assertThat(state(run(Window.ALL, AS_OF))).isEqualTo("SUCCEEDED");
  }
}
