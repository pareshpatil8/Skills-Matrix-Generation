package com.smg.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.longThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.smg.assessment.RunService;
import com.smg.assessment.Selectors;
import com.smg.ingest.gitlab.GitLabDiscovery;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** Inbox drain against H2; the GitLab delta collection itself is mocked (T07 owns it). */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@ActiveProfiles("test")
class WebhookDrainTest {
  static final AtomicLong GITLAB_IDS = new AtomicLong(70_000);

  @Autowired JdbcClient jdbc;
  @Autowired WebhookDrain drain;
  @Autowired Clock clock;
  @MockitoBean RunService runs;
  @MockitoBean GitLabDiscovery discovery;

  static Selectors only(long project) {
    return new Selectors(null, Set.of(project), null, null, null, null, null, null, false);
  }

  @BeforeEach
  void clean() {
    reset(runs, discovery);
    jdbc.sql("DELETE FROM source_event").update(); // other classes share the database; this test owns the whole inbox
  }

  long endpoint() {
    return WebhookFixtures.endpoint(jdbc, true);
  }

  /** Returns the internal project id; the GitLab id is {@code gitlabId}. */
  long project(long endpoint, long gitlabId, String status) {
    jdbc.sql("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) VALUES (?, ?, ?, ?)")
        .params(endpoint, gitlabId, "g/p" + gitlabId, status).update();
    return jdbc.sql("SELECT id FROM gitlab_project WHERE endpoint_id = ? AND gitlab_project_id = ?").params(endpoint, gitlabId)
        .query(Long.class).single();
  }

  long event(long endpoint, Long gitlabProject, String status, OffsetDateTime statusAt) {
    OffsetDateTime now = OffsetDateTime.now(clock);
    String key = UUID.randomUUID().toString();
    jdbc.sql("INSERT INTO source_event (endpoint_id, idempotency_key, event_type, external_project_id, received_at, "
            + "headers_json, process_status, status_at) VALUES (?, ?, 'PUSH', ?, ?, '{}', ?, ?)")
        .params(endpoint, key, gitlabProject, now, status, statusAt == null ? now : statusAt).update();
    return jdbc.sql("SELECT id FROM source_event WHERE idempotency_key = ?").param(key).query(Long.class).single();
  }

  long event(long endpoint, Long gitlabProject) {
    return event(endpoint, gitlabProject, "RECEIVED", null);
  }

  record Row(String status, String reason) {}

  Row row(long id) {
    return jdbc.sql("SELECT process_status AS status, process_reason AS reason FROM source_event WHERE id = ?").param(id)
        .query(Row.class).single();
  }

  @Test
  void eventsOfOneProjectCollapseToOneSubmissionAndAreProcessed() {
    long ep = endpoint();
    long gl = GITLAB_IDS.incrementAndGet();
    long project = project(ep, gl, "ACTIVE");
    long a = event(ep, gl);
    long b = event(ep, gl);
    long c = event(ep, gl);
    assertThat(drain.drain()).isEqualTo(3);
    verify(runs, times(1)).start(RunService.RunType.TARGETED_DELTA, null, only(project), "webhook");
    assertThat(List.of(row(a), row(b), row(c))).containsOnly(new Row("PROCESSED", "delta sync submitted for 3 events"));
    assertThat(drain.drain()).isZero(); // nothing left, nothing resubmitted
    verify(runs, times(1)).start(RunService.RunType.TARGETED_DELTA, null, only(project), "webhook");
  }

  @Test
  void singleEventHasTheShortReasonAndProjectsAreSubmittedSeparately() {
    long ep = endpoint();
    long g1 = GITLAB_IDS.incrementAndGet();
    long g2 = GITLAB_IDS.incrementAndGet();
    long p1 = project(ep, g1, "ACTIVE");
    long p2 = project(ep, g2, "ACTIVE");
    long a = event(ep, g1);
    event(ep, g2);
    event(ep, g1); // later event of the first project joins its group
    assertThat(drain.drain()).isEqualTo(3);
    verify(runs).start(RunService.RunType.TARGETED_DELTA, null, only(p1), "webhook");
    verify(runs).start(RunService.RunType.TARGETED_DELTA, null, only(p2), "webhook");
    assertThat(row(a).reason()).isEqualTo("delta sync submitted for 2 events");
    long solo = event(ep, g2);
    drain.drain();
    assertThat(row(solo)).isEqualTo(new Row("PROCESSED", "delta sync submitted"));
  }

  @Test
  void sameGitlabProjectIdOnAnotherEndpointIsADifferentProject() {
    long ep1 = endpoint();
    long ep2 = endpoint();
    long gl = GITLAB_IDS.incrementAndGet();
    long p1 = project(ep1, gl, "ACTIVE");
    project(ep2, gl, "ACTIVE");
    event(ep1, gl);
    drain.drain();
    verify(runs, times(1)).start(any(), any(), any(), any());
    verify(runs).start(RunService.RunType.TARGETED_DELTA, null, only(p1), "webhook");
  }

  @Test
  void failedSubmitMarksEveryEventOfTheProjectFailedWithTheReason() {
    long ep = endpoint();
    long gl = GITLAB_IDS.incrementAndGet();
    long project = project(ep, gl, "ACTIVE");
    when(runs.start(RunService.RunType.TARGETED_DELTA, null, only(project), "webhook"))
        .thenThrow(new IllegalStateException("x".repeat(500)));
    long a = event(ep, gl);
    long b = event(ep, gl);
    assertThat(drain.drain()).isEqualTo(2);
    assertThat(row(a).status()).isEqualTo("FAILED");
    assertThat(row(b).status()).isEqualTo("FAILED");
    assertThat(row(a).reason()).hasSize(200).startsWith("IllegalStateException: xxx");
  }

  @Test
  void shortFailureReasonIsKeptWhole() {
    long ep = endpoint();
    long gl = GITLAB_IDS.incrementAndGet();
    long project = project(ep, gl, "ACTIVE");
    when(runs.start(RunService.RunType.TARGETED_DELTA, null, only(project), "webhook")).thenThrow(new IllegalStateException("boom"));
    long a = event(ep, gl);
    drain.drain();
    assertThat(row(a)).isEqualTo(new Row("FAILED", "IllegalStateException: boom"));
  }

  @Test
  void eventsWithoutProjectOrForUntrackedOrInactiveProjectsAreIgnoredWithAReason() {
    long ep = endpoint();
    long inactive = GITLAB_IDS.incrementAndGet();
    project(ep, inactive, "MISSING");
    long none = event(ep, null);
    long unknown = event(ep, GITLAB_IDS.incrementAndGet());
    long unknown2 = event(ep, GITLAB_IDS.incrementAndGet());
    long gone = event(ep, inactive);
    assertThat(drain.drain()).isEqualTo(4);
    assertThat(row(none)).isEqualTo(new Row("IGNORED", "no project in payload"));
    assertThat(row(unknown)).isEqualTo(new Row("IGNORED", "project not tracked"));
    assertThat(row(unknown2)).isEqualTo(new Row("IGNORED", "project not tracked"));
    assertThat(row(gone)).isEqualTo(new Row("IGNORED", "project not tracked"));
    verify(runs, never()).start(any(), any(), any(), any());
    verify(discovery, times(1)).refresh(ep); // once per endpoint and drain, and never for a known (MISSING) project
  }

  @Test
  void anUnknownProjectIsDiscoveredAndThenSynced() {
    long ep = endpoint();
    long gl = GITLAB_IDS.incrementAndGet();
    long[] created = new long[1];
    doAnswer(i -> {
      created[0] = project(ep, gl, "ACTIVE");
      return 1;
    }).when(discovery).refresh(ep);
    long a = event(ep, gl);
    assertThat(drain.drain()).isEqualTo(1);
    assertThat(row(a).status()).isEqualTo("PROCESSED");
    verify(runs).start(RunService.RunType.TARGETED_DELTA, null, only(created[0]), "webhook");
  }

  @Test
  void aFreshClaimIsLeftAloneAndAStaleOneIsTakenOver() {
    long ep = endpoint();
    long gl = GITLAB_IDS.incrementAndGet();
    project(ep, gl, "ACTIVE");
    OffsetDateTime now = OffsetDateTime.now(clock);
    long fresh = event(ep, gl, "PROCESSING", now.minusMinutes(9));
    long stale = event(ep, gl, "PROCESSING", now.minusMinutes(11));
    long done = event(ep, gl, "PROCESSED", now.minusDays(1));
    assertThat(drain.drain()).isEqualTo(1);
    assertThat(row(stale).status()).isEqualTo("PROCESSED");
    assertThat(row(fresh).status()).isEqualTo("PROCESSING");
    assertThat(row(done).status()).isEqualTo("PROCESSED");
  }

  @Test
  void claimIsCompareAndSetSoOnlyOnePodWins() {
    long ep = endpoint();
    long id = event(ep, 1L);
    OffsetDateTime now = OffsetDateTime.now(clock);
    assertThat(drain.claim(id, now, now.minusMinutes(10))).isTrue();
    assertThat(drain.claim(id, now, now.minusMinutes(10))).isFalse();
  }

  @Test
  void aRowAnotherPodClaimedFirstIsSkipped() {
    long ep = endpoint();
    long gl = GITLAB_IDS.incrementAndGet();
    project(ep, gl, "ACTIVE");
    long lost = event(ep, gl);
    long won = event(ep, gl);
    WebhookDrain racing = spy(new WebhookDrain(jdbc, runs, discovery, clock));
    doReturn(false).when(racing).claim(eq(lost), any(), any());
    assertThat(racing.drain()).isEqualTo(1);
    assertThat(row(lost).status()).isEqualTo("RECEIVED");
    assertThat(row(won).status()).isEqualTo("PROCESSED");
  }

  @Test
  void aBatchIsBoundedAndOldestFirst() {
    long ep = endpoint();
    long first = event(ep, null);
    for (int i = 0; i < WebhookDrain.BATCH; i++) {
      event(ep, null);
    }
    assertThat(drain.drain()).isEqualTo(WebhookDrain.BATCH);
    assertThat(row(first).status()).isEqualTo("IGNORED");
    assertThat(drain.drain()).isEqualTo(1);
  }
}
