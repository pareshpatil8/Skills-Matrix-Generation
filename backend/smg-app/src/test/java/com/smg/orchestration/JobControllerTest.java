package com.smg.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.smg.assessment.TestRuns;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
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

/** PR-F015 REST surface: CONTROL_JOBS required, denials and outcomes audited, input validated. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class JobControllerTest {
  static final AtomicLong RUNS = new AtomicLong(1000);
  static final String BASE = "/api/v1/jobs/runs/";

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired JobService jobs;
  @Autowired TaskEngine engine;

  static RequestPostProcessor operator() {
    return user("ops").authorities(() -> "CONTROL_JOBS");
  }

  /** SPA double-submit CSRF token, as in SecurityTest. */
  static RequestPostProcessor xsrf() {
    return req -> {
      req.setCookies(new Cookie("XSRF-TOKEN", "t"));
      req.addHeader("X-XSRF-TOKEN", "t");
      return req;
    };
  }

  ResultActions call(String path, RequestPostProcessor who) throws Exception {
    return mvc.perform(post(BASE + path).with(who).with(xsrf()));
  }

  long newRun(String... fingerprints) {
    long run = TestRuns.create(jdbc, RUNS.incrementAndGet());
    for (String fp : fingerprints) {
      jobs.submitOrAttach(run, new TaskSpec("EXTRACT", fp + run, 0, Set.of()));
    }
    return run;
  }

  long audits(String action, String outcome, String actor, long run) {
    return jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE category = 'JOB_CONTROL' AND action = ? AND outcome = ? "
        + "AND actor_name = ? AND target_type = 'RUN' AND target_id = ?")
        .params(action, outcome, actor, String.valueOf(run)).query(Long.class).single();
  }

  @Test
  void pauseResumeCancelRetryAndPriorityWorkAndAreAudited() throws Exception {
    long run = newRun("a", "b");
    call(run + "/pause", operator()).andExpect(status().isOk()).andExpect(jsonPath("$.tasks").value(2));
    call(run + "/resume", operator()).andExpect(status().isOk()).andExpect(jsonPath("$.tasks").value(2));
    mvc.perform(put(BASE + run + "/priority").with(operator()).with(xsrf()).contentType(MediaType.APPLICATION_JSON)
        .content("{\"value\":9}")).andExpect(status().isOk()).andExpect(jsonPath("$.tasks").value(2));
    call(run + "/retry", operator()).andExpect(status().isOk()).andExpect(jsonPath("$.tasks").value(0));
    call(run + "/cancel", operator()).andExpect(status().isOk()).andExpect(jsonPath("$.tasks").value(2));

    for (String action : new String[] {"PAUSE", "RESUME", "REPRIORITIZE", "RETRY", "CANCEL"}) {
      assertThat(audits(action, "SUCCESS", "ops", run)).as(action).isEqualTo(1);
    }
    assertThat(jdbc.sql("SELECT COUNT(*) FROM analysis_task WHERE state = 'CANCELED' AND priority = 9")
        .query(Long.class).single()).isGreaterThanOrEqualTo(2);
  }

  @Test
  void pausedRunIsNotClaimableThroughTheApi() throws Exception {
    long run = newRun("only");
    long task = jdbc.sql("SELECT task_id FROM task_subscriber WHERE run_id = ?").param(run).query(Long.class).single();
    call(run + "/pause", operator()).andExpect(status().isOk());
    // other tests leave READY tasks behind, so check the paused one specifically
    jdbc.sql("UPDATE analysis_task SET priority = 100000 WHERE id = ?").param(task).update();
    assertThat(engine.claimNext("api-test", Duration.ofMinutes(1)).map(Lease::taskId)).isNotEqualTo(java.util.Optional.of(task));
    call(run + "/resume", operator()).andExpect(status().isOk());
    assertThat(engine.claimNext("api-test", Duration.ofMinutes(1)).orElseThrow().taskId()).isEqualTo(task);
  }

  @Test
  void unknownRunIs404AndAuditedAsFailure() throws Exception {
    long run = RUNS.incrementAndGet();
    call(run + "/pause", operator()).andExpect(status().isNotFound());
    assertThat(audits("PAUSE", "FAILURE", "ops", run)).isEqualTo(1);
  }

  @Test
  void callerWithoutControlJobsIsDeniedAndTheDenialIsAudited() throws Exception {
    long run = newRun("a");
    RequestPostProcessor viewer = user("viewer").authorities(() -> "VIEW_ASSESSMENTS");
    call(run + "/cancel", viewer).andExpect(status().isForbidden());
    mvc.perform(put(BASE + run + "/priority").with(viewer).with(xsrf()).contentType(MediaType.APPLICATION_JSON)
        .content("{\"value\":1}")).andExpect(status().isForbidden());

    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'ACCESS_DENIED' AND outcome = 'DENIED' "
        + "AND actor_name = 'viewer' AND target_id = ?").param("POST " + BASE + run + "/cancel")
        .query(Long.class).single()).isEqualTo(1);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM task_subscriber WHERE run_id = ? AND status = 'ACTIVE'").param(run)
        .query(Long.class).single()).isEqualTo(1);
    assertThat(audits("CANCEL", "SUCCESS", "viewer", run)).isZero();
  }

  @Test
  void anonymousCallerIsRejected() throws Exception {
    mvc.perform(post(BASE + "1/pause").with(xsrf())).andExpect(status().isUnauthorized());
  }

  @Test
  void invalidInputIsRejectedBeforeAnyWork() throws Exception {
    long run = newRun("a");
    call("0/pause", operator()).andExpect(status().isBadRequest());
    for (String body : new String[] {"{\"value\":1001}", "{\"value\":-1001}", "{}", "nope"}) {
      mvc.perform(put(BASE + run + "/priority").with(operator()).with(xsrf()).contentType(MediaType.APPLICATION_JSON)
          .content(body)).andExpect(status().isBadRequest());
    }
    assertThat(audits("REPRIORITIZE", "SUCCESS", "ops", run)).isZero();
  }
}
