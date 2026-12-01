package com.smg.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.smg.assessment.TestRuns;
import com.smg.audit.AuditService;
import com.smg.ingest.gitlab.GitLabCollector;
import com.smg.ingest.gitlab.GitLabDiscovery;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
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

/** PR-F013 targeted refresh (service and REST) and the throttle ops endpoint (PR-F044). */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RefreshTest {
  static final AtomicLong RUNS = new AtomicLong(5000);

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired DataSource ds;
  @Autowired GitLabCollector collector;
  final GitLabDiscovery discovery = org.mockito.Mockito.mock(GitLabDiscovery.class);
  @Autowired AuditService audit;

  final TestDb.MutableClock clock = new TestDb.MutableClock(java.time.Instant.parse("2026-03-01T10:00:10Z"));

  long newRun() {
    return TestRuns.create(jdbc, RUNS.incrementAndGet());
  }

  RefreshService service() {
    return new RefreshService(ds, collector, discovery, audit, clock);
  }

  long endpoint() {
    String name = "ep-" + UUID.randomUUID();
    jdbc.sql("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('GITLAB', ?, ?)")
        .params(name, "https://" + name + ".example").update();
    return jdbc.sql("SELECT id FROM source_endpoint WHERE name = ?").param(name).query(Long.class).single();
  }

  long project(long endpoint, String status) {
    jdbc.sql("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
        + "VALUES (?, ?, ?, ?)").params(endpoint, RUNS.incrementAndGet(), "g/p" + RUNS.get(), status).update();
    return jdbc.sql("SELECT id FROM gitlab_project WHERE endpoint_id = ? AND gitlab_project_id = ?")
        .params(endpoint, RUNS.get()).query(Long.class).single();
  }

  long audits(long run, String outcome, String reason) {
    return jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE category = 'JOB_CONTROL' AND action = 'REFRESH' "
        + "AND outcome = ? AND target_type = 'RUN' AND target_id = ? AND reason = ?")
        .params(outcome, String.valueOf(run), reason).query(Long.class).single();
  }

  @Test
  void refreshSubmitsOneDeltaTaskPerActiveProjectOfTheEndpointAndSharesWithinTheMinute() {
    long ep = endpoint();
    long p1 = project(ep, "ACTIVE");
    long p2 = project(ep, "ACTIVE");
    project(ep, "EXCLUDED");
    project(endpoint(), "ACTIVE"); // another endpoint's project is not refreshed
    long run = newRun();
    RefreshService service = service();

    List<Long> tasks = service.refresh(run, ep, Set.of(), "ops");
    org.mockito.Mockito.verify(discovery).refresh(ep);

    assertThat(tasks).hasSize(2);
    assertThat(jdbc.sql("SELECT task_type FROM analysis_task WHERE id IN (?, ?)").params(tasks.get(0), tasks.get(1))
        .query(String.class).list()).containsOnly(GitLabCollector.TASK_TYPE);
    assertThat(jdbc.sql("SELECT compatibility_fingerprint FROM analysis_task WHERE id IN (?, ?)")
        .params(tasks.get(0), tasks.get(1)).query(String.class).list())
        .allMatch(f -> f.endsWith(":all:" + clock.instant().getEpochSecond() / 60 * 60))
        .extracting(f -> Long.parseLong(f.split(":")[2])).containsExactlyInAnyOrder(p1, p2); // gitlab:ep:project:..
    assertThat(audits(run, "SUCCESS", "tasks=2")).isEqualTo(1);

    clock.advance(Duration.ofSeconds(49));
    assertThat(service.refresh(newRun(), ep, Set.of(), "ops")).as("same minute, shared tasks").isEqualTo(tasks);
    clock.advance(Duration.ofSeconds(1));
    List<Long> later = service.refresh(newRun(), ep, Set.of(), "ops");
    assertThat(later).hasSize(2).doesNotContainAnyElementsOf(tasks);
  }

  @Test
  void refreshCanTargetProjectsOrEverything() {
    long ep = endpoint();
    long p1 = project(ep, "ACTIVE");
    project(ep, "ACTIVE");
    RefreshService service = service();

    assertThat(service.refresh(newRun(), null, Set.of(p1), "ops")).hasSize(1);
    assertThat(service.refresh(newRun(), ep, Set.of(p1), "ops")).hasSize(1);
    assertThat(service.refresh(newRun(), null, Set.of(), "ops").size()).isGreaterThanOrEqualTo(2);
    long empty = newRun();
    assertThat(service.refresh(empty, endpoint(), Set.of(), "ops")).isEmpty();
    assertThat(audits(empty, "SUCCESS", "tasks=0")).isEqualTo(1);
  }

  @Test
  void unknownInactiveOrForeignProjectsAreRejectedAndAudited() {
    long ep = endpoint();
    long excluded = project(ep, "EXCLUDED");
    long foreign = project(endpoint(), "ACTIVE");
    RefreshService service = service();
    for (long bad : new long[] {excluded, foreign, 999_999_999L}) {
      long run = newRun();
      Long endpointId = bad == foreign ? Long.valueOf(ep) : null;
      assertThatThrownBy(() -> service.refresh(run, endpointId, Set.of(bad), "ops"))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(audits(run, "FAILURE", "unknown, inactive or out-of-scope project among [" + bad + "]")).isEqualTo(1);
    }
  }

  static RequestPostProcessor runner() {
    return user("runner").authorities(() -> "RUN_ASSESSMENT");
  }

  static RequestPostProcessor xsrf() {
    return req -> {
      req.setCookies(new Cookie("XSRF-TOKEN", "t"));
      req.addHeader("X-XSRF-TOKEN", "t");
      return req;
    };
  }

  ResultActions refresh(String body, RequestPostProcessor who) throws Exception {
    return mvc.perform(post("/api/v1/jobs/refresh").with(who).with(xsrf()).contentType(MediaType.APPLICATION_JSON)
        .content(body));
  }

  @Test
  void restRefreshReturnsTaskIdsAndIsAudited() throws Exception {
    long ep = endpoint();
    long p1 = project(ep, "ACTIVE");
    long run = newRun();

    refresh("{\"runId\":" + run + ",\"endpointId\":" + ep + "}", runner()).andExpect(status().isOk())
        .andExpect(jsonPath("$.taskIds.length()").value(1));
    assertThat(audits(run, "SUCCESS", "tasks=1")).isEqualTo(1);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'REFRESH' AND actor_name = 'runner' "
        + "AND target_id = ?").param(String.valueOf(run)).query(Long.class).single()).isEqualTo(1);

    long run2 = newRun();
    refresh("{\"runId\":" + run2 + ",\"projectIds\":[" + p1 + "]}", runner()).andExpect(status().isOk())
        .andExpect(jsonPath("$.taskIds.length()").value(1));
  }

  @Test
  void restRejectsBadProjectsAndBadInput() throws Exception {
    long run = newRun();
    refresh("{\"runId\":" + run + ",\"projectIds\":[999999999]}", runner()).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.detail").value("unknown, inactive or out-of-scope project among [999999999]"));
    assertThat(audits(run, "FAILURE", "unknown, inactive or out-of-scope project among [999999999]")).isEqualTo(1);
    for (String body : new String[] {"{}", "{\"runId\":0}", "{\"runId\":1,\"endpointId\":0}",
        "{\"runId\":1,\"projectIds\":[0]}", "nope"}) {
      refresh(body, runner()).andExpect(status().isBadRequest());
    }
  }

  /** R3 #5: only runs created by run start accept tasks; the refusal is audited. */
  @Test
  void anUnknownRunIsRejectedWith404AndAudited() throws Exception {
    long unknown = RUNS.incrementAndGet();
    assertThatThrownBy(() -> service().refresh(unknown, endpoint(), Set.of(), "ops"))
        .isInstanceOf(RunNotFoundException.class);
    assertThat(audits(unknown, "FAILURE", "404 NOT_FOUND \"Run " + unknown + " not found\"")).isEqualTo(1);
    long unknown2 = RUNS.incrementAndGet();
    refresh("{\"runId\":" + unknown2 + "}", runner()).andExpect(status().isNotFound());
    assertThat(jdbc.sql("SELECT COUNT(*) FROM run_control WHERE run_id IN (?, ?)").params(unknown, unknown2)
        .query(Long.class).single()).isZero();
  }

  @Test
  void restRequiresRunAssessment() throws Exception {
    refresh("{\"runId\":1}", user("viewer").authorities(() -> "CONTROL_JOBS")).andExpect(status().isForbidden());
    mvc.perform(post("/api/v1/jobs/refresh").with(xsrf()).contentType(MediaType.APPLICATION_JSON).content("{\"runId\":1}"))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void opsEndpointShowsThrottleStateForOperatorsOnly() throws Exception {
    mvc.perform(get("/api/v1/ops/orchestration").with(user("ops").authorities(() -> "CONTROL_JOBS")))
        .andExpect(status().isOk()).andExpect(jsonPath("$.throttled").isBoolean())
        .andExpect(jsonPath("$.cpu").isNumber()).andExpect(jsonPath("$.heap").isNumber())
        .andExpect(jsonPath("$.cpuMax").value(0.85)).andExpect(jsonPath("$.heapMax").value(0.85));
    mvc.perform(get("/api/v1/ops/orchestration").with(user("v").authorities(() -> "VIEW_ASSESSMENTS")))
        .andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/ops/orchestration")).andExpect(status().isUnauthorized());
  }
}
