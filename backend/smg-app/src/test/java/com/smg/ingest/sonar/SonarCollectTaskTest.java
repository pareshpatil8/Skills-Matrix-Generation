package com.smg.ingest.sonar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.smg.assessment.TestRuns;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** SONAR_COLLECT: linked projects only, shared by as-of, limitations are not failures, an unreachable server retries. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class, properties = {
    "spring.datasource.url=jdbc:h2:mem:t11-sonar-task;MODE=Oracle;DB_CLOSE_DELAY=-1",
    "smg.sources.allow-plaintext-http=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SonarCollectTaskTest {
  static final Instant AS_OF = Instant.parse("2026-06-01T00:00:00Z");

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired SonarCollectTask task;
  @Autowired TaskEngine engine;
  SonarStub stub;

  @AfterEach
  void stop() {
    stub.close();
    jdbc.sql("UPDATE analysis_task SET state = 'CANCELED', lease_owner = NULL, lease_until = NULL "
        + "WHERE state IN ('PENDING', 'READY')").update(); // nothing may stay claimable for the next test
  }

  static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b) {
    return b.with(user("admin").authorities((GrantedAuthority) () -> "MANAGE_SOURCES"))
        .cookie(new Cookie("XSRF-TOKEN", "t")).header("X-XSRF-TOKEN", "t").contentType(MediaType.APPLICATION_JSON);
  }

  /** A Sonar endpoint on the stub, GitLab project {@code path} linked to key {@code key}, and run {@code run}. */
  void setUp(String webservices, String path, long run) throws Exception {
    stub = new SonarStub(webservices);
    String loc = mvc.perform(as(post("/api/v1/credentials")).content("{\"alias\":\"t11-" + run + "\",\"secret\":\"tok\"}"))
        .andExpect(status().isCreated()).andReturn().getResponse().getHeader("Location");
    String credential = loc.substring(loc.lastIndexOf('/') + 1);
    loc = mvc.perform(as(post("/api/v1/sources")).content("{\"kind\":\"SONARQUBE\",\"name\":\"t11-" + run + "\",\"baseUrl\":\""
        + stub.url() + "\",\"credentialAliasId\":" + credential + ",\"secret\":\"tok\",\"enabled\":true}"))
        .andExpect(status().isCreated()).andReturn().getResponse().getHeader("Location");
    long endpoint = Long.parseLong(loc.substring(loc.lastIndexOf('/') + 1));
    jdbc.sql("INSERT INTO app_user (username, display_name, password_hash) VALUES (?, 'op', 'x')").param("t11-" + run).update();
    jdbc.sql("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('GITLAB', ?, ?)")
        .params("gl-" + run, "https://gl-" + run + ".example.internal").update();
    long gitlab = jdbc.sql("SELECT id FROM source_endpoint WHERE name = ?").param("gl-" + run).query(Long.class).single();
    jdbc.sql("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
        + "VALUES (?, ?, ?, 'ACTIVE')").params(gitlab, run, path).update();
    jdbc.sql("INSERT INTO sonar_project_link (endpoint_id, gitlab_project_ref, project_id, sonar_project_key, created_by) "
        + "VALUES (?, ?, ?, ?, (SELECT id FROM app_user WHERE username = ?))")
        .params(endpoint, "linked/" + run, project(path), "key:" + run, "t11-" + run).update();
    TestRuns.create(jdbc, run);
  }

  long project(String path) {
    return jdbc.sql("SELECT id FROM gitlab_project WHERE path_with_namespace = ?").param(path).query(Long.class).single();
  }

  String state(long taskId) {
    return jdbc.sql("SELECT state || ' ' || COALESCE(result_json, last_error, '-') FROM analysis_task WHERE id = ?")
        .param(taskId).query(String.class).single();
  }

  @Test
  void onlyALinkedProjectGetsATaskAndRunsWithTheSameAsOfShareIt() throws Exception {
    setUp("webservices-list.json", "linked/21", 21);
    TestRuns.create(jdbc, 22);
    jdbc.sql("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
        + "SELECT endpoint_id, 2100, 'unlinked/21', 'ACTIVE' FROM gitlab_project WHERE path_with_namespace = 'linked/21'")
        .update();
    assertThat(task.taskType()).isEqualTo("SONAR_COLLECT");
    assertThat(task.submit(21, project("unlinked/21"), AS_OF)).isEmpty();
    Set<Long> first = task.submit(21, project("linked/21"), AS_OF);
    assertThat(first).hasSize(1);
    assertThat(task.submit(22, project("linked/21"), AS_OF)).isEqualTo(first);
    assertThat(task.submit(22, project("linked/21"), AS_OF.plusSeconds(60))).isNotEqualTo(first);
    long linked = project("linked/21");
    jdbc.sql("UPDATE gitlab_project SET path_with_namespace = 'renamed/21' WHERE id = ?").param(linked).update();
    assertThat(task.submit(22, linked, AS_OF)).as("a rename keeps the link").isEqualTo(first);
    assertThat(jdbc.sql("SELECT compatibility_fingerprint FROM analysis_task WHERE id = ?").param(first.iterator().next())
        .query(String.class).single()).matches("sonar:\\d+:" + AS_OF.getEpochSecond());
    assertThat(jdbc.sql("SELECT COUNT(*) FROM task_subscriber WHERE task_id = ?").param(first.iterator().next())
        .query(Long.class).single()).isEqualTo(2);
  }

  @Test
  void anUnsupportedCapabilityIsALimitationNotAFailure() throws Exception {
    setUp("webservices-list.community.json", "linked/23", 23);
    long id = task.submit(23, project("linked/23"), AS_OF).iterator().next();
    Lease lease = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    assertThat(lease.taskId()).isEqualTo(id);
    task.run(lease);
    assertThat(state(id)).isEqualTo("SUCCEEDED {\"limitations\":1}");
    assertThat(stub.count("/api/issues/search")).isEqualTo(1);
  }

  @Test
  void aFullyCapableServerHasNoLimitations() throws Exception {
    setUp("webservices-list.developer.json", "linked/24", 24);
    long id = task.submit(24, project("linked/24"), AS_OF).iterator().next();
    Lease lease = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    assertThat(lease.taskId()).isEqualTo(id);
    task.run(lease);
    assertThat(state(id)).isEqualTo("SUCCEEDED {\"limitations\":0}");
  }

  @Test
  void anUnreachableServerFailsTheAttemptForRetry() throws Exception {
    setUp("webservices-list.json", "linked/25", 25);
    stub.status.put("/api/server/version", 500);
    long id = task.submit(25, project("linked/25"), AS_OF).iterator().next();
    Lease lease = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    assertThat(lease.taskId()).isEqualTo(id);
    task.run(lease);
    assertThat(state(id)).startsWith("RETRY_WAIT SonarQube request failed");
  }
}
