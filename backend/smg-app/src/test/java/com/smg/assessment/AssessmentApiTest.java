package com.smg.assessment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.json.JsonMapper;

/** HTTP boundary: RBAC and audit on profiles and runs, frozen scope, task sharing between overlapping runs. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AssessmentApiTest {
  static final Cookie XSRF = new Cookie("XSRF-TOKEN", "t");
  static final AtomicLong IDS = new AtomicLong(90_000);
  static final String WINDOW = "\"from\":\"2025-01-01T00:00:00Z\",\"to\":\"2026-01-01T00:00:00Z\"";

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  final String tag = UUID.randomUUID().toString().substring(0, 8);
  final List<Long> runs = new ArrayList<>();
  long endpoint;
  long p1;
  long p2;
  long dev;

  @BeforeEach
  void seed() {
    if (jdbc.sql("SELECT COUNT(*) FROM app_user WHERE username = 't23-op'").query(Long.class).single() == 0) {
      jdbc.sql("INSERT INTO app_user (username, display_name, password_hash) VALUES ('t23-op', 'op', 'x')").update();
    }
    jdbc.sql("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('GITLAB', ?, ?)")
        .params("t23-" + tag, "https://t23-" + tag + ".example").update();
    endpoint = jdbc.sql("SELECT id FROM source_endpoint WHERE name = ?").param("t23-" + tag).query(Long.class).single();
    p1 = project("t23/" + tag + "/a");
    p2 = project("t23/" + tag + "/b");
    jdbc.sql("INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) VALUES (?, ?, ?, 'D')")
        .params(endpoint, IDS.incrementAndGet(), "t23-" + tag).update();
    dev = jdbc.sql("SELECT id FROM developer WHERE username = ?").param("t23-" + tag).query(Long.class).single();
  }

  /** Other classes wipe methodology versions and developers; never leave a run pointing at either. */
  @AfterEach
  void unpin() {
    jdbc.sql("DELETE FROM run_launch WHERE requester = 't23-op'").update();
    runs.forEach(r -> {
      jdbc.sql("UPDATE assessment_run SET methodology_version_id = NULL WHERE id = ?").param(r).update();
      jdbc.sql("DELETE FROM run_scope_developer WHERE run_id = ?").param(r).update();
    });
  }

  long project(String path) {
    long gitlabId = IDS.incrementAndGet();
    jdbc.sql("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
        + "VALUES (?, ?, ?, 'ACTIVE')").params(endpoint, gitlabId, path).update();
    return jdbc.sql("SELECT id FROM gitlab_project WHERE endpoint_id = ? AND gitlab_project_id = ?")
        .params(endpoint, gitlabId).query(Long.class).single();
  }

  static RequestPostProcessor as(String permission) {
    return user("t23-op").authorities(() -> permission);
  }

  ResultActions post(String path, String json, String permission) throws Exception {
    return post(path, json, permission, java.util.UUID.randomUUID().toString());
  }

  ResultActions post(String path, String json, String permission, String key) throws Exception {
    return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path).cookie(XSRF)
        .header("X-XSRF-TOKEN", "t").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
        .content(json).with(as(permission)));
  }

  long json(ResultActions result, String field) throws Exception {
    return JsonMapper.builder().build().readTree(result.andReturn().getResponse().getContentAsString()).path(field)
        .asLong();
  }

  long start(String body) throws Exception {
    long run = json(post("/api/v1/assessment-runs", body, "RUN_ASSESSMENT").andExpect(status().isCreated()), "runId");
    runs.add(run);
    return run;
  }

  String selectors(String projects) {
    return "{\"projects\":[" + projects + "],\"developers\":[" + dev + "]," + WINDOW + "}";
  }

  long audits(String action, String outcome, String target) {
    return jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = ? AND outcome = ? AND actor_name = 't23-op' "
        + "AND target_id = ?").params(action, outcome, target).query(Long.class).single();
  }

  /** R7 #10 (DRD §11.1): a retried launch with the same key returns the first run; a failed one frees its key. */
  @Test
  void aLaunchRetriedWithTheSameIdempotencyKeyReturnsTheFirstRun() throws Exception {
    String body = "{\"runType\":\"BASELINE\",\"selectors\":" + selectors(String.valueOf(p1)) + "}";
    String key = "launch-" + tag;
    long run = json(post("/api/v1/assessment-runs", body, "RUN_ASSESSMENT", key).andExpect(status().isCreated()),
        "runId");
    runs.add(run);
    assertThat(json(post("/api/v1/assessment-runs", body, "RUN_ASSESSMENT", key).andExpect(status().isCreated()),
        "runId")).isEqualTo(run);
    assertThat(audits("RUN_START", "SUCCESS", String.valueOf(run))).isOne();

    String bad = "{\"runType\":\"BASELINE\",\"selectors\":{\"projects\":[999999999]}}";
    post("/api/v1/assessment-runs", bad, "RUN_ASSESSMENT", "failed-" + tag).andExpect(status().is4xxClientError());
    assertThat(jdbc.sql("SELECT COUNT(*) FROM run_launch WHERE idempotency_key = ?").param("failed-" + tag)
        .query(Long.class).single()).isZero();

    jdbc.sql("INSERT INTO run_launch (requester, idempotency_key) VALUES ('t23-op', ?)").param("busy-" + tag).update();
    post("/api/v1/assessment-runs", body, "RUN_ASSESSMENT", "busy-" + tag).andExpect(status().isConflict());

    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/assessment-runs")
        .cookie(XSRF).header("X-XSRF-TOKEN", "t").contentType(MediaType.APPLICATION_JSON).content(body)
        .with(as("RUN_ASSESSMENT"))).andExpect(status().isBadRequest());
    post("/api/v1/assessment-runs", body, "RUN_ASSESSMENT", " ").andExpect(status().isBadRequest());
    post("/api/v1/assessment-runs", body, "RUN_ASSESSMENT", "k".repeat(101)).andExpect(status().isBadRequest());
  }

  /** AT-02 over HTTP: profile versions are kept, the run's members stay frozen; everything is permissioned. */
  @Test
  void profilesAndRunsArePermissionedAuditedAndFrozen() throws Exception {
    String profile = "{\"name\":\"t23-" + tag + "\",\"selectors\":" + selectors(String.valueOf(p1)) + "}";
    post("/api/v1/assessment-profiles", profile, "VIEW_ASSESSMENTS").andExpect(status().isForbidden());
    assertThat(audits("ACCESS_DENIED", "DENIED", "POST /api/v1/assessment-profiles")).isPositive();
    post("/api/v1/assessment-profiles", "{\"name\":\"x\",\"selectors\":{\"months\":3}}", "RUN_ASSESSMENT")
        .andExpect(status().isBadRequest());
    post("/api/v1/assessment-profiles", "{\"name\":\" \",\"selectors\":{}}", "RUN_ASSESSMENT")
        .andExpect(status().isBadRequest());
    long id = json(post("/api/v1/assessment-profiles", profile, "RUN_ASSESSMENT").andExpect(status().isCreated())
        .andExpect(jsonPath("$.versionNo").value(1)), "profileId");
    assertThat(audits("PROFILE_CREATED", "SUCCESS", String.valueOf(id))).isOne();

    post("/api/v1/assessment-runs", "{\"runType\":\"BASELINE\",\"profileId\":" + id + "}", "CONTROL_JOBS")
        .andExpect(status().isForbidden());
    post("/api/v1/assessment-runs", "{\"runType\":\"BASELINE\"}", "RUN_ASSESSMENT").andExpect(status().isBadRequest());
    post("/api/v1/assessment-runs", "{\"profileId\":" + id + "}", "RUN_ASSESSMENT").andExpect(status().isBadRequest());
    long run = start("{\"runType\":\"BASELINE\",\"profileId\":" + id + "}");
    assertThat(audits("RUN_START", "SUCCESS", String.valueOf(run))).isOne();

    post("/api/v1/assessment-profiles/" + id + "/versions", selectors(p1 + "," + p2), "RUN_ASSESSMENT")
        .andExpect(status().isCreated()).andExpect(jsonPath("$.versionNo").value(2));
    post("/api/v1/assessment-profiles/" + id + "/versions", "{}", "CONTROL_JOBS").andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/assessment-runs/" + run).with(as("VIEW_ASSESSMENTS"))).andExpect(status().isOk())
        .andExpect(jsonPath("$.runType").value("BASELINE")).andExpect(jsonPath("$.projects.length()").value(1))
        .andExpect(jsonPath("$.projects[0]").value((int) p1)).andExpect(jsonPath("$.developers.length()").value(1))
        .andExpect(jsonPath("$.developers[0]").value((int) dev))
        .andExpect(jsonPath("$.executionState").value("QUEUED"))
        .andExpect(jsonPath("$.publicationState").value("UNPUBLISHED"))
        .andExpect(jsonPath("$.windowFrom").value("2025-01-01T00:00:00Z"))
        .andExpect(jsonPath("$.sourceCutoff").value("2026-01-01T00:00:00Z"))
        .andExpect(jsonPath("$.scopeKey").isString())
        .andExpect(jsonPath("$.methodologyVersionId").hasJsonPath())
        .andExpect(jsonPath("$.profileVersionId").value(jdbc.sql("SELECT id FROM profile_version WHERE profile_id = ? "
            + "AND version_no = 1").param(id).query(Integer.class).single()));
    mvc.perform(get("/api/v1/assessment-runs/" + run).with(as("CONTROL_JOBS"))).andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/assessment-runs/999999999").with(as("RUN_ASSESSMENT"))).andExpect(status().isNotFound());

    // PR-F015: the job controls work on a started run and are audited
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .post("/api/v1/jobs/runs/" + run + "/pause").cookie(XSRF).header("X-XSRF-TOKEN", "t")
        .with(as("CONTROL_JOBS"))).andExpect(status().isOk()).andExpect(jsonPath("$.tasks").value(3));
    assertThat(audits("PAUSE", "SUCCESS", String.valueOf(run))).isOne();
  }

  /** UI-09: the estimate is permissioned, validated and writes nothing. */
  @Test
  void theEstimateIsPermissionedValidatedAndReadOnly() throws Exception {
    String body = "{\"selectors\":" + selectors(String.valueOf(p1)) + "}";
    long before = jdbc.sql("SELECT COUNT(*) FROM assessment_run").query(Long.class).single();
    post("/api/v1/assessment-runs/estimate", body, "VIEW_ASSESSMENTS").andExpect(status().isForbidden());
    post("/api/v1/assessment-runs/estimate", body, "RUN_ASSESSMENT").andExpect(status().isOk())
        .andExpect(jsonPath("$.projects").value(1)).andExpect(jsonPath("$.developers").value(1))
        .andExpect(jsonPath("$.sourceVersions").value(0)).andExpect(jsonPath("$.aiParts").value(0))
        .andExpect(jsonPath("$.reused").value(0)).andExpect(jsonPath("$.toAnalyse").value(0));
    post("/api/v1/assessment-runs/estimate", "{\"profileId\":0}", "RUN_ASSESSMENT")
        .andExpect(status().isBadRequest());
    post("/api/v1/assessment-runs/estimate", "{}", "RUN_ASSESSMENT").andExpect(status().isBadRequest());
    assertThat(jdbc.sql("SELECT COUNT(*) FROM assessment_run").query(Long.class).single()).isEqualTo(before);
  }

  /** Run list: newest first, paginated, permissioned. */
  @Test
  void listsRunsNewestFirst() throws Exception {
    long id = json(post("/api/v1/assessment-profiles", "{\"name\":\"t26-" + tag + "\",\"selectors\":"
        + selectors(String.valueOf(p1)) + "}", "RUN_ASSESSMENT"), "profileId");
    long oldest = start("{\"runType\":\"BASELINE\",\"profileId\":" + id + "}");
    long older = start("{\"runType\":\"BASELINE\",\"profileId\":" + id + "}");
    long newer = start("{\"runType\":\"SCHEDULED_DELTA\",\"profileId\":" + id + "}");
    long total = jdbc.sql("SELECT COUNT(*) FROM assessment_run").query(Long.class).single();
    mvc.perform(get("/api/v1/assessment-runs?size=2").with(as("VIEW_ASSESSMENTS"))).andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(total)).andExpect(jsonPath("$.page").value(0))
        .andExpect(jsonPath("$.size").value(2)).andExpect(jsonPath("$.items.length()").value(2))
        .andExpect(jsonPath("$.items[0].id").value(newer))
        .andExpect(jsonPath("$.items[0].runType").value("SCHEDULED_DELTA"))
        .andExpect(jsonPath("$.items[0].scopeKey").isString())
        .andExpect(jsonPath("$.items[0].executionState").value("QUEUED"))
        .andExpect(jsonPath("$.items[0].publicationState").value("UNPUBLISHED"))
        .andExpect(jsonPath("$.items[0].createdAt").isString()).andExpect(jsonPath("$.items[1].id").value(older));
    mvc.perform(get("/api/v1/assessment-runs?page=1&size=2").with(as("RUN_ASSESSMENT"))).andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(2)).andExpect(jsonPath("$.items[0].id").value(oldest));
    mvc.perform(get("/api/v1/assessment-runs").with(as("VIEW_ASSESSMENTS"))).andExpect(status().isOk())
        .andExpect(jsonPath("$.size").value(50)).andExpect(jsonPath("$.items[0].id").value(newer));
    mvc.perform(get("/api/v1/assessment-runs").with(as("CONTROL_JOBS"))).andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/assessment-runs?size=0").with(as("VIEW_ASSESSMENTS"))).andExpect(status().isBadRequest());
  }

  List<String> taskTypes(long run) {
    return jdbc.sql("SELECT t.task_type FROM task_subscriber s JOIN analysis_task t ON t.id = s.task_id "
        + "WHERE s.run_id = ? AND t.task_type <> 'SCORE' ORDER BY t.id").param(run).query(String.class).list();
  }

  List<Long> collection(long run) {
    return jdbc.sql("SELECT t.id FROM task_subscriber s JOIN analysis_task t ON t.id = s.task_id "
        + "WHERE s.run_id = ? AND t.task_type = 'GITLAB_COLLECT' ORDER BY t.id").param(run).query(Long.class).list();
  }

  /** PR-F013/F014, AT-05: a targeted delta subscribes only to its projects and shares equivalent tasks. */
  @Test
  void overlappingRunsShareTasksAndATargetedDeltaRedoesNothingAlreadyDone() throws Exception {
    long baseline = start("{\"runType\":\"BASELINE\",\"selectors\":" + selectors(p1 + "," + p2) + "}");
    long delta = start("{\"runType\":\"TARGETED_DELTA\",\"selectors\":" + selectors(String.valueOf(p1)) + "}");
    assertThat(taskTypes(delta)).containsExactly("GITLAB_COLLECT", "IDENTITY_ATTRIBUTE", "EXTRACT");
    List<Long> shared = collection(delta);
    assertThat(collection(baseline)).hasSize(2).containsAll(shared);
    jdbc.sql("UPDATE analysis_task SET state = 'SUCCEEDED' WHERE id = ?").param(shared.get(0)).update();
    long again = start("{\"runType\":\"TARGETED_DELTA\",\"selectors\":" + selectors(String.valueOf(p1)) + "}");
    assertThat(collection(again)).isEqualTo(shared);
    assertThat(jdbc.sql("SELECT state FROM analysis_task WHERE id = ?").param(shared.get(0)).query(String.class)
        .single()).isEqualTo("SUCCEEDED"); // attached, not re-queued
    String later = "{\"projects\":[" + p1 + "],\"from\":\"2025-01-01T00:00:00Z\",\"to\":\"2026-02-01T00:00:00Z\"}";
    long next = start("{\"runType\":\"TARGETED_DELTA\",\"selectors\":" + later + "}");
    assertThat(collection(next)).hasSize(1).doesNotContainAnyElementsOf(shared); // resumes from the stored cursors
  }
}
