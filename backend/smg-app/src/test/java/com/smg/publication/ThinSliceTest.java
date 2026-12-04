package com.smg.publication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.smg.assessment.RunService;
import com.smg.assessment.Selectors;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import com.smg.orchestration.TaskHandler;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * M1 thin slice on its own database, with GitLab and Qwen stubbed at the HTTP boundary: profile, baseline run,
 * collection, attribution, extraction, analysis, validation, scoring, publication, snapshot; then a methodology change
 * and re-score move the projection while the first snapshot stays unchanged (AT-13).
 */
@SpringBootTest(classes = com.smg.app.SmgApplication.class, properties = {
    "spring.datasource.url=jdbc:h2:mem:t24-slice;MODE=Oracle;DB_CLOSE_DELAY=-1",
    "smg.sources.allow-plaintext-http=true", "smg.ai.qwen.allow-plaintext-http=true", "smg.ai.qwen.model=qwen-test",
    "smg.ai.qwen.retry-max-attempts=1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ThinSliceTest {
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final long GITLAB_PROJECT = 4;
  static final long GITLAB_USER = 1; // the MR author in contracts/gitlab/mr-list.json
  static final String FILE = "src/main/java/Repo.java";
  static final String DIFF = "@@ -1,2 +1,3 @@\n class Repo {\n+  String q = \"SELECT * FROM t WHERE id = ?\";\n }";
  static final Cookie XSRF = new Cookie("XSRF-TOKEN", "t");
  static final HttpServer STUB = start();
  /** Qwen's reply content, computed when the ANALYZE request arrives. */
  static volatile Function<JdbcClient, String> qwenContent;
  static JdbcClient stubJdbc;
  static final AtomicInteger QWEN_CALLS = new AtomicInteger();

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired TaskEngine engine;
  @Autowired List<TaskHandler> handlers;
  @Autowired RunService runs;

  @DynamicPropertySource
  static void urls(DynamicPropertyRegistry r) {
    r.add("smg.ai.qwen.base-url", () -> base() + "/qwen");
  }

  @AfterAll
  static void stop() {
    STUB.stop(0);
  }

  static String base() {
    return "http://127.0.0.1:" + STUB.getAddress().getPort();
  }

  static HttpServer start() {
    try {
      HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      s.createContext("/", ThinSliceTest::handle);
      s.start();
      return s;
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /** GitLab: one merged MR with one Java change; everything else empty. Qwen: one finding on that change. */
  static void handle(HttpExchange ex) throws IOException {
    String path = ex.getRequestURI().getPath();
    String mr = "/api/v4/projects/" + GITLAB_PROJECT + "/merge_requests";
    String updated = OffsetDateTime.now(ZoneOffset.UTC).minusDays(30).truncatedTo(ChronoUnit.SECONDS).toString();
    String body;
    if (path.equals("/qwen/v1/chat/completions")) {
      QWEN_CALLS.incrementAndGet();
      ObjectNode reply = JSON.createObjectNode().put("id", "c1").put("model", "qwen-test");
      reply.putArray("choices").addObject().put("finish_reason", "stop").putObject("message")
          .put("role", "assistant").put("content", qwenContent.apply(stubJdbc));
      reply.putObject("usage").put("prompt_tokens", 10).put("completion_tokens", 10);
      body = reply.toString();
    } else if (path.equals(mr)) {
      body = "[" + mrJson(updated) + "]";
    } else if (path.equals("/api/v4/version")) {
      body = "{\"version\":\"18.1.1-ee\"}";
    } else if (path.equals(mr + "/1/diffs")) {
      ObjectNode file = JSON.createObjectNode();
      file.put("old_path", FILE).put("new_path", FILE).put("diff", DIFF).put("new_file", false)
          .put("renamed_file", false).put("deleted_file", false);
      body = JSON.createArrayNode().add(file).toString();
    } else if (path.equals(mr + "/1/approvals")) {
      body = "{\"approved_by\":[]}";
    } else if (path.startsWith("/api/v4/projects/" + GITLAB_PROJECT + "/")) {
      body = "[]";
    } else {
      ex.sendResponseHeaders(404, -1);
      ex.close();
      return;
    }
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().add("Content-Type", "application/json");
    ex.sendResponseHeaders(200, bytes.length);
    ex.getResponseBody().write(bytes);
    ex.close();
  }

  static String mrJson(String updated) {
    return "{\"id\":101,\"iid\":1,\"project_id\":" + GITLAB_PROJECT + ",\"title\":\"Parameterize\",\"state\":\"merged\","
        + "\"created_at\":\"" + updated + "\",\"updated_at\":\"" + updated + "\",\"merged_at\":\"" + updated + "\","
        + "\"author\":{\"id\":" + GITLAB_USER + ",\"username\":\"admin\",\"name\":\"Administrator\"},"
        + "\"sha\":\"8888888888888888888888888888888888888888\",\"source_branch\":\"f\",\"target_branch\":\"main\"}";
  }

  /** The finding Qwen returns: parameterized SQL on lines 1-2 of the changed file, by the MR author. */
  static String finding(JdbcClient db) {
    Map<String, Object> ids = db.sql("SELECT v.id AS version, d.id AS developer, c.id AS competency, "
        + "c.taxonomy_version_id AS taxonomy FROM source_object_version v JOIN source_object o ON o.id = v.source_object_id "
        + "JOIN developer d ON d.gitlab_user_id = ? JOIN competency c ON c.code = 'JAVA_SPRING_BOOT_ENGINEERING' "
        + "WHERE o.object_type = 'MERGE_REQUEST'").param(GITLAB_USER).query().singleRow();
    ObjectNode f = JSON.createObjectNode().put("objectVersionId", ((Number) ids.get("VERSION")).longValue())
        .put("path", FILE).put("lineFrom", 1).put("lineTo", 2)
        .put("developerId", ((Number) ids.get("DEVELOPER")).longValue()).put("contributionType", "AUTHOR")
        .put("technology", "language:java").put("competencyId", ((Number) ids.get("COMPETENCY")).longValue())
        .put("taxonomyVersionId", ((Number) ids.get("TAXONOMY")).longValue()).put("claimType", "PARAMETERIZED_SQL")
        .put("action", "Binds the id as a JDBC placeholder").put("complexityRationale", "simple")
        .put("corroboration", "language:java").put("confidence", 0.9).put("limitations", "");
    return "{\"findings\":[" + f + "]}";
  }

  /** Lenient gate (one source suffices) so the slice yields a number; {@code points} sets the proficiency scale. */
  static String params(double points) {
    return "{\"experimental\":true,\"mapping\":[{\"claimType\":\"PARAMETERIZED_SQL\",\"technology\":\"language:java\","
        + "\"dimension\":\"RESILIENCE_SECURITY\",\"weight\":1,\"indicators\":[\"JAVA_SPRING_BOOT_ENGINEERING/SECURITY\"]}],"
        + "\"sufficiency\":{\"*\":{\"minIndicators\":1,\"minDepth\":0.1,\"minAttribution\":0.5,\"minSources\":1,"
        + "\"minVerifiedShare\":0,\"strongValue\":0.5}},\"weights\":{\"*\":{\"IMPLEMENTATION_DEPTH\":0.25,"
        + "\"QUALITY\":0.25,\"VERIFICATION\":0,\"RESILIENCE_SECURITY\":0.25,\"BREADTH\":0.25}},\"partialFactor\":0.5,"
        + "\"decay\":0.5,\"pointsPerUnit\":" + points + ",\"eci\":{\"*\":{\"weights\":{\"EVIDENCE_COVERAGE\":1,"
        + "\"ATTRIBUTION_RELIABILITY\":1,\"INDEPENDENT_CORROBORATION\":1,\"RECENCY\":1,\"VALIDATION_QUALITY\":1},"
        + "\"minVerifiedShare\":0.5,\"minAttribution\":0.7,\"attributionCap\":50,\"minSources\":1,\"targetSources\":3,"
        + "\"corroborationCap\":60,\"horizonDays\":1000,\"staleDays\":730,\"recencyCap\":40}}}";
  }

  MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, String username, String permission) {
    return b.with(user(username).authorities(() -> permission)).cookie(XSRF).header("X-XSRF-TOKEN", "t")
        .contentType(MediaType.APPLICATION_JSON);
  }

  long id(String sql, Object... params) {
    return jdbc.sql(sql).params(List.of(params)).query(Long.class).single();
  }

  /** Submit, approve and so activate a methodology through the API (four eyes). */
  void activate(long methodology) throws Exception {
    mvc.perform(as(post("/api/v1/methodologies/{id}/submit", methodology), "author", "MANAGE_METHODOLOGY"))
        .andExpect(status().isNoContent());
    mvc.perform(as(post("/api/v1/methodologies/{id}/approve", methodology), "approver", "APPROVE_METHODOLOGY")
        .content("{\"sampleReviewRef\":\"sample-1\"}")).andExpect(status().isOk());
  }

  long methodology(String name, double points) {
    jdbc.sql("INSERT INTO methodology_version (name, taxonomy_version_id, mapping_rule_version, params_json, status) "
        + "SELECT ?, id, 'slice-map', ?, 'DRAFT' FROM taxonomy_version WHERE status = 'ACTIVE'")
        .params(name, params(points)).update();
    long id = id("SELECT id FROM methodology_version WHERE name = ?", name);
    // V36 generic level descriptors (PR-F057), required to submit.
    jdbc.sql("INSERT INTO level_descriptor (methodology_version_id, technology_code, score_level, label, interpretation) "
        + "SELECT ?, technology_code, score_level, label, interpretation FROM level_descriptor WHERE "
        + "methodology_version_id = (SELECT id FROM methodology_version WHERE name = 'Pilot methodology (EXPERIMENTAL)')")
        .param(id).update();
    return id;
  }

  /** Runs every claimable task with its real handler; a deferred task's wait is ended as if time passed. */
  void drain() {
    Map<String, TaskHandler> byType = handlers.stream().collect(Collectors.toMap(TaskHandler::taskType, h -> h));
    for (int i = 0; i < 100; i++) {
      Optional<Lease> lease = engine.claimNext("slice", Duration.ofMinutes(5));
      if (lease.isEmpty()) {
        if (jdbc.sql("UPDATE analysis_task SET lease_until = NULL WHERE state = 'RETRY_WAIT'").update() == 0) {
          return;
        }
        continue;
      }
      byType.get(lease.get().taskType()).run(lease.get());
    }
    throw new AssertionError("tasks did not drain");
  }

  JsonNode getJson(String url) throws Exception {
    return JSON.readTree(mvc.perform(as(get(url), "viewer", "VIEW_ASSESSMENTS")).andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString());
  }

  @Test
  void profileToSnapshotThenMethodologyChangeKeepsTheSnapshot() throws Exception {
    stubJdbc = jdbc;
    qwenContent = ThinSliceTest::finding;
    for (String u : List.of("author", "approver", "op")) {
      jdbc.sql("INSERT INTO app_user (username, display_name, password_hash) VALUES (?, ?, 'x')").params(u, u).update();
    }
    jdbc.sql("UPDATE taxonomy_version SET status = 'ACTIVE', active_slot = 1, activated_at = CURRENT_TIMESTAMP, "
        + "approved_by = (SELECT id FROM app_user WHERE username = 'approver')").update();
    // GitLab source with its credential alias, the project and the MR author as a developer.
    mvc.perform(as(post("/api/v1/credentials"), "op", "MANAGE_SOURCES")
        .content("{\"alias\":\"gl\",\"secret\":\"glpat-test\"}")).andExpect(status().isCreated());
    long alias = id("SELECT id FROM credential_alias WHERE alias = 'gl'");
    mvc.perform(as(post("/api/v1/sources"), "op", "MANAGE_SOURCES").content("{\"kind\":\"GITLAB\",\"name\":\"gl\","
        + "\"baseUrl\":\"" + base() + "\",\"credentialAliasId\":" + alias + ",\"secret\":\"glpat-test\",\"enabled\":true}"))
        .andExpect(status().isCreated());
    long endpoint = id("SELECT id FROM source_endpoint WHERE name = 'gl'");
    jdbc.sql("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
        + "VALUES (?, ?, 'g/app', 'ACTIVE')").params(endpoint, GITLAB_PROJECT).update();
    jdbc.sql("INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) "
        + "VALUES (?, ?, 'admin', 'Administrator')").params(endpoint, GITLAB_USER).update();
    long first = methodology("slice-v1", 2.5);
    activate(first);
    // Org-wide 12-month profile and its baseline run.
    long profile = JSON.readTree(mvc.perform(as(post("/api/v1/assessment-profiles"), "op", "RUN_ASSESSMENT")
        .content("{\"name\":\"org\",\"selectors\":{\"months\":12}}")).andExpect(status().isCreated()).andReturn()
        .getResponse().getContentAsString()).path("profileId").asLong();
    long baseline = runs.start(RunService.RunType.BASELINE, profile, null, "op");
    drain();

    JsonNode run = getJson("/api/v1/runs/" + baseline + "/results");
    assertThat(run.path("executionState").asString()).isEqualTo("SUCCEEDED");
    assertThat(run.path("publicationState").asString()).isEqualTo("FINALIZED");
    JsonNode result = run.path("results").path("items").path(0);
    assertThat(result.path("proficiency").isNumber()).isTrue();
    assertThat(result.path("eci").isNumber()).isTrue();
    long score = result.path("scoreId").asLong();
    JsonNode explanation = getJson("/api/v1/competency-results/" + score + "/explanation");
    assertThat(explanation.path("evidence").path(0).path("path").asString()).isEqualTo(FILE);
    JsonNode current = getJson("/api/v1/profiles/current").path("items");
    assertThat(current.size()).isOne();
    assertThat(current.path(0).path("result").path("scoreId").asLong()).isEqualTo(score);
    JsonNode snapshots = getJson("/api/v1/snapshots").path("items");
    assertThat(snapshots.size()).isOne();
    long snapshot = snapshots.path(0).path("id").asLong();
    String before = getJson("/api/v1/snapshots/" + snapshot + "/results").toString();
    assertThat(before).contains("\"scoreId\":" + score);

    // AT-13: a methodology change re-scores (zero Qwen calls) and moves the projection; the snapshot stays.
    assertThat(QWEN_CALLS.get()).isOne();
    activate(methodology("slice-v2", 5));
    drain();
    JsonNode moved = getJson("/api/v1/profiles/current").path("items").path(0).path("result");
    assertThat(moved.path("scoreId").asLong()).isNotEqualTo(score);
    assertThat(moved.path("proficiency").decimalValue()).isNotEqualByComparingTo(result.path("proficiency")
        .decimalValue());
    assertThat(getJson("/api/v1/snapshots").path("total").asLong()).isEqualTo(2);
    assertThat(getJson("/api/v1/snapshots/" + snapshot + "/results").toString()).isEqualTo(before);
    assertThat(QWEN_CALLS.get()).isOne(); // invariant 17: re-scoring reads stored observations only
  }
}
