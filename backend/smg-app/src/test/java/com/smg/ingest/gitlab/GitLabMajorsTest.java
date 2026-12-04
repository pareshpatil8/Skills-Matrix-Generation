package com.smg.ingest.gitlab;

import static com.smg.ingest.gitlab.GitLabStub.array;
import static com.smg.ingest.gitlab.GitLabStub.fixture;
import static org.assertj.core.api.Assertions.assertThat;

import com.smg.assessment.TestRuns;
import com.smg.audit.AuditService;
import com.smg.ingest.gitlab.GitLabCollector.Window;
import com.smg.ingest.gitlab.GitLabStub.Reply;
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.JobService;
import com.smg.orchestration.TaskEngine;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.JsonNode;

/** T50: fixtures per GitLab major (16 to 19) in both MR diff shapes; each collects and the readers read the result. */
class GitLabMajorsTest {
  static final String MR1 = GitLabCollectorTest.MR1;

  /** Collects one MR on a stub of the given major; {@code shape} is the endpoint that answers. */
  static JsonNode collect(int major, String shape) {
    GitLabStub stub = GitLabClientTest.stub();
    try {
      IngestDb db = new IngestDb(stub.base());
      TestRuns.create(db.jdbc, 1);
      DataSourceTransactionManager txm = new DataSourceTransactionManager(db.ds);
      TaskEngine engine = EngineFixture.engine(db.ds, db.clock);
      JobService jobs = new JobService(db.ds, txm, engine, org.mockito.Mockito.mock(AuditService.class));
      GitLabCollector collector = new GitLabCollector(db.endpoints(d -> { }), db.ds, txm, engine, jobs,
          new GitFetchDiffTask(db.endpoints(d -> { }), null, db.ds, txm, engine, db.clock), Duration.ofMinutes(10), db.clock);
      db.jdbc.sql("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
          + "VALUES (?, 4, 'g/p4', 'ACTIVE')").param(db.endpointId).update();
      long projectId = db.count("SELECT id FROM gitlab_project");
      stub.ok("/version", fixture("majors/" + major + "/version.json"))
          .ok(GitLabCollectorTest.MR, array(GitLabCollectorTest.mr(101, "2026-05-02T00:00:00Z")))
          .ok(MR1 + "/commits", fixture("mr-commits.json"))
          .ok(MR1 + "/discussions", fixture("mr-discussions.json"))
          .ok(MR1 + "/approvals", fixture("mr-approvals-ce.json"))
          .ok(GitLabCollectorTest.COMMITS, "[]").ok(GitLabCollectorTest.PIPELINES, "[]");
      if (shape.equals("diffs")) {
        stub.ok(MR1 + "/diffs", fixture("majors/" + major + "/mr-diffs.json"));
      } else {
        stub.on(MR1 + "/diffs", new Reply(404, Map.of(), "")).ok(MR1 + "/changes", fixture("majors/" + major + "/mr-changes.json"));
      }
      collector.submit(1, projectId, Window.ALL, Instant.parse("2026-06-01T00:00:00Z"));
      collector.run(engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow());
      assertThat(db.jdbc.sql("SELECT state FROM analysis_task").query(String.class).single()).isEqualTo("SUCCEEDED");
      JsonNode stored = GitLabStub.json(db.jdbc.sql("SELECT payload_json FROM source_object_version v JOIN source_object o "
          + "ON o.id = v.source_object_id WHERE o.object_type = 'MERGE_REQUEST'").query(String.class).single());
      db.close();
      return stored;
    } finally {
      stub.close();
    }
  }

  @Test
  void everyMajorGivesTheSameStoredShapeFromEitherEndpoint() {
    for (int major : List.of(16, 17, 18, 19)) {
      for (String shape : List.of("diffs", "changes")) {
        JsonNode stored = collect(major, shape);
        JsonNode files = stored.path("changes").path("changes");
        assertThat(files).as(major + " " + shape).hasSize(2);
        assertThat(files.get(0).path("new_path").asString()).isEqualTo("README");
        assertThat(files.get(1).path("diff").asString()).contains("+1.9.8");
        assertThat(files.get(1).path("renamed_file").asBoolean()).isFalse();
        assertThat(GitDiffSplit.of(stored)).isEmpty();
        assertThat(RevisionPayload.slim(stored).path("changes").path("changes")).hasSize(2);
      }
    }
  }
}
