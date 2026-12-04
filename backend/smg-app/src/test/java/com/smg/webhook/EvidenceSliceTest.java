package com.smg.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * T11 evidence slice: a webhook push starts a targeted run; GitLab and Sonar collection, attribution, extraction,
 * Qwen analysis and scoring run on the real workers against HTTP stubs; the evidence API then shows the accepted
 * observation with exact provenance. Own database and context (workers on), so no shared-test rows are touched.
 */
@SpringBootTest(classes = com.smg.app.SmgApplication.class, properties = {
    "spring.datasource.url=jdbc:h2:mem:t11-slice;MODE=Oracle;DB_CLOSE_DELAY=-1", "smg.worker.enabled=true",
    "smg.sources.allow-plaintext-http=true", "smg.ai.qwen.allow-plaintext-http=true", "smg.ai.qwen.model=qwen-test"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EvidenceSliceTest {
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final Path SONAR = Path.of("../../contracts/sonarqube");
  static final String PATH = "src/main/java/Repo.java";
  static final String DIFF = "@@ -1,2 +1,4 @@\n class Repo {\n+  String q = \"SELECT * FROM t WHERE id = ?\";\n"
      + "+  void c() { }\n }";
  static final long GITLAB_PROJECT = 15; // the push fixture's project id
  static final long AUTHOR = 501;
  static Stubs stubs;

  /** One server: GitLab under /gl, SonarQube (Community: no pull requests) under /sq and Qwen. */
  static final class Stubs implements AutoCloseable {
    final HttpServer server;
    volatile Supplier<String> qwen = () -> "{\"findings\":[]}";

    Stubs() throws IOException {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
      server.createContext("/", this::handle);
      server.start();
    }

    String url() {
      return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    static String fixture(String name) throws IOException {
      return Files.readString(SONAR.resolve(name));
    }

    private String reply(String path) throws IOException {
      String when = Instant.now().minus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString();
      return switch (path) {
        case "/gl/api/v4/version" -> "{\"version\":\"18.1.1-ee\"}";
        case "/gl/api/v4/projects" -> "[{\"id\":" + GITLAB_PROJECT + ",\"path_with_namespace\":\"slice/app\"}]";
        case "/gl/api/v4/projects/15/merge_requests" -> "[{\"id\":5001,\"iid\":7,\"state\":\"opened\",\"created_at\":\""
            + when + "\",\"updated_at\":\"" + when + "\",\"author\":{\"id\":" + AUTHOR
            + ",\"username\":\"ann\",\"name\":\"Ann Dev\"}}]";
        case "/gl/api/v4/projects/15/merge_requests/7/commits" ->
            "[{\"id\":\"c0ffee\",\"author_name\":\"Ann Dev\",\"author_email\":\"ann@example.test\"}]";
        case "/gl/api/v4/projects/15/merge_requests/7/changes" -> JSON.createObjectNode().set("changes",
            JSON.createArrayNode().add(JSON.createObjectNode().put("old_path", PATH).put("new_path", PATH)
                .put("diff", DIFF))).toString();
        case "/gl/api/v4/projects/15/merge_requests/7/approvals" -> "{\"approved_by\":[]}";
        case "/gl/api/v4/projects/15/merge_requests/7/discussions", "/gl/api/v4/projects/15/repository/commits",
            "/gl/api/v4/projects/15/pipelines" -> "[]";
        case "/sq/api/server/version" -> fixture("server-version.txt");
        case "/sq/api/webservices/list" -> fixture("webservices-list.community.json");
        case "/sq/api/measures/component" -> fixture("measures-component.json");
        case "/sq/api/issues/search" -> fixture("issues-search.json");
        case "/sq/api/project_branches/list" -> fixture("project-branches-list.json");
        case "/sq/api/project_analyses/search" -> fixture("project-analyses-search.json");
        case "/v1/chat/completions" -> JSON.createObjectNode().put("id", "chatcmpl-1").set("choices",
            JSON.createArrayNode().add(JSON.createObjectNode().set("message", JSON.createObjectNode()
                .put("role", "assistant").put("content", qwen.get())).put("finish_reason", "stop")))
            .toString().replaceFirst("\\}$", ",\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}");
        default -> null;
      };
    }

    private void handle(HttpExchange ex) throws IOException {
      ex.getRequestBody().readAllBytes();
      String body = reply(ex.getRequestURI().getPath());
      byte[] bytes = (body == null ? "{}" : body).getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(body == null ? 404 : 200, bytes.length);
      ex.getResponseBody().write(bytes);
      ex.close();
    }

    @Override
    public void close() {
      server.stop(0);
    }
  }

  @BeforeAll
  static void start() throws IOException {
    stubs = new Stubs();
  }

  @AfterAll
  static void stop() {
    stubs.close();
  }

  @DynamicPropertySource
  static void qwen(DynamicPropertyRegistry registry) throws IOException {
    start();
    registry.add("smg.ai.qwen.base-url", stubs::url);
  }

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired WebhookSecrets secrets;
  @Autowired WebhookDrain drain;
  @Autowired com.smg.orchestration.DeltaScheduler scheduler;

  static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, String permission) {
    return b.with(user("admin").authorities((GrantedAuthority) () -> permission)).cookie(new Cookie("XSRF-TOKEN", "t"))
        .header("X-XSRF-TOKEN", "t").contentType(MediaType.APPLICATION_JSON);
  }

  long source(String kind, String url) throws Exception {
    String loc = mvc.perform(as(post("/api/v1/credentials"), "MANAGE_SOURCES")
        .content("{\"alias\":\"slice-" + kind + "\",\"secret\":\"token-" + kind + "\"}")).andExpect(status().isCreated())
        .andReturn().getResponse().getHeader("Location");
    String credential = loc.substring(loc.lastIndexOf('/') + 1);
    loc = mvc.perform(as(post("/api/v1/sources"), "MANAGE_SOURCES").content("{\"kind\":\"" + kind + "\",\"name\":\"slice-"
        + kind + "\",\"baseUrl\":\"" + url + "\",\"credentialAliasId\":" + credential + ",\"secret\":\"token-" + kind
        + "\",\"enabled\":true}"))
        .andExpect(status().isCreated()).andReturn().getResponse().getHeader("Location");
    return Long.parseLong(loc.substring(loc.lastIndexOf('/') + 1));
  }

  long count(String sql, Object... params) {
    return jdbc.sql(sql).params(params).query(Long.class).single();
  }

  /** Waits (bounded) until the run's work is finished; the assertions below are on the final state only. */
  void awaitQuiet() throws InterruptedException {
    String open = "SELECT COUNT(*) FROM analysis_task WHERE state NOT IN ('SUCCEEDED', 'FAILED_TERMINAL', 'QUARANTINED', "
        + "'CANCELED')";
    for (int i = 0; i < 600 && (count(open) > 0 || count("SELECT COUNT(*) FROM analysis_task WHERE task_type = 'SCORE'") == 0); i++) {
      Thread.sleep(200);
    }
  }

  @Test
  void aWebhookPushYieldsAcceptedEvidenceWithExactProvenance() throws Exception {
    jdbc.sql("INSERT INTO app_user (username, display_name, password_hash) VALUES ('slice-op', 'op', 'x')").update();
    long gitlab = source("GITLAB", stubs.url() + "/gl");
    long sonar = source("SONARQUBE", stubs.url() + "/sq");
    secrets.set(gitlab, WebhookFixtures.SECRET, "admin");
    assertThat(scheduler.discover()).isOne(); // the daily discovery tick reads the stubbed projects list
    assertThat(jdbc.sql("SELECT status FROM gitlab_project WHERE endpoint_id = ? AND gitlab_project_id = ?")
        .params(gitlab, GITLAB_PROJECT).query(String.class).single()).isEqualTo("ACTIVE");
    mvc.perform(as(post("/api/v1/sources/" + sonar + "/sonar/links"), "MANAGE_SOURCES")
        .content("{\"gitlabProjectRef\":\"slice/app\",\"sonarProjectKey\":\"slice:app\"}"))
        .andExpect(status().isCreated());
    // the pilot taxonomy and methodology (V11, V18) are DRAFT: activate them for this database
    jdbc.sql("UPDATE taxonomy_version SET status = 'ACTIVE', active_slot = 1, activated_at = CURRENT_TIMESTAMP, "
        + "approved_by = (SELECT id FROM app_user WHERE username = 'slice-op') WHERE status = 'DRAFT'").update();
    jdbc.sql("UPDATE methodology_version SET status = 'ACTIVE', active_slot = 1, activated_at = CURRENT_TIMESTAMP "
        + "WHERE status = 'DRAFT'").update();
    stubs.qwen = () -> {
      long version = count("SELECT v.id FROM source_object_version v JOIN source_object o ON o.id = v.source_object_id "
          + "WHERE o.object_type = 'MERGE_REQUEST'");
      long developer = count("SELECT id FROM developer WHERE gitlab_user_id = ?", AUTHOR);
      long competency = count("SELECT c.id FROM competency c WHERE c.code = 'JAVA_SPRING_BOOT_ENGINEERING'");
      long taxonomy = count("SELECT taxonomy_version_id FROM competency WHERE id = ?", competency);
      ObjectNode finding = JSON.createObjectNode().put("objectVersionId", version).put("path", PATH).put("lineFrom", 1)
          .put("lineTo", 2).put("developerId", developer).put("contributionType", "AUTHOR")
          .put("technology", "language:java").put("competencyId", competency).put("taxonomyVersionId", taxonomy)
          .put("claimType", "PARAMETERIZED_SQL").put("action", "Binds the id as a JDBC placeholder")
          .put("complexityRationale", "simple").put("corroboration", "language:java").put("confidence", 0.8)
          .put("limitations", "");
      return JSON.createObjectNode().set("findings", JSON.createArrayNode().add(finding)).toString();
    };

    mvc.perform(WebhookFixtures.delivery(gitlab, "push", WebhookFixtures.SECRET)).andExpect(status().isAccepted());
    assertThat(drain.drain()).isEqualTo(1);
    awaitQuiet();

    // Sonar was collected in the run chain; the Community server has no pull requests: a limitation, not a failure.
    // Extraction records per-developer coverage as unsupported (T41, CR-05).
    assertThat(jdbc.sql("SELECT state || ' ' || COALESCE(result_json, last_error) FROM analysis_task WHERE task_type = 'SONAR_COLLECT'")
        .query(String.class).list()).containsExactly("SUCCEEDED {\"limitations\":1}");
    assertThat(jdbc.sql("SELECT evidence || ' ' || status FROM sonar_coverage WHERE project_key = 'slice:app' "
        + "ORDER BY evidence").query(String.class).list()).containsExactly("ANALYSES AVAILABLE",
        "BRANCHES AVAILABLE", "DEVELOPER_COVERAGE UNAVAILABLE", "ISSUES AVAILABLE", "MEASURES AVAILABLE", "PULL_REQUESTS UNAVAILABLE");
    // attribution: the MR author and the Sonar issue's SCM author
    assertThat(jdbc.sql("SELECT o.object_type || ' ' || l.role FROM contribution_link l JOIN source_object_version v "
        + "ON v.id = l.object_version_id JOIN source_object o ON o.id = v.source_object_id "
        + "WHERE o.object_type IN ('MERGE_REQUEST', 'SONAR_ISSUE') ORDER BY 1").query(String.class).list())
        .containsExactly("MERGE_REQUEST AUTHOR", "SONAR_ISSUE SONAR_AUTHOR");
    assertThat(count("SELECT COUNT(*) FROM technical_observation")).isOne();
    assertThat(jdbc.sql("SELECT outcome FROM claim_validation").query(String.class).list()).containsExactly("VERIFIED");

    long score = count("SELECT s.id FROM competency_score s JOIN competency c ON c.id = s.competency_id "
        + "WHERE c.code = 'JAVA_SPRING_BOOT_ENGINEERING'");
    long developer = count("SELECT id FROM developer WHERE gitlab_user_id = ?", AUTHOR);
    JsonNode evidence = JSON.readTree(mvc.perform(as(get("/api/v1/competency-results/" + score + "/evidence"),
        "VIEW_ASSESSMENTS")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    assertThat(evidence.path("total").asLong()).isOne();
    JsonNode item = evidence.path("items").path(0);
    assertThat(item.path("claimType").asString()).isEqualTo("PARAMETERIZED_SQL");
    assertThat(item.path("validation").path("outcome").asString()).isEqualTo("VERIFIED");
    assertThat(item.path("attribution").path("developerId").asLong()).isEqualTo(developer);
    assertThat(item.path("attribution").path("role").asString()).isEqualTo("AUTHOR");
    JsonNode ref = item.path("references").path(0);
    assertThat(ref.path("system").asString()).isEqualTo("GITLAB");
    assertThat(ref.path("path").asString()).isEqualTo(PATH);
    assertThat(ref.path("lineFrom").asInt()).isEqualTo(1);
    assertThat(ref.path("lineTo").asInt()).isEqualTo(2);
    assertThat(ref.path("revision").asInt()).isEqualTo(1);
    assertThat(ref.path("sourceAvailable").asBoolean()).isTrue();
    assertThat(evidence.toString()).doesNotContain("SELECT * FROM t"); // references only, never source text
  }
}
