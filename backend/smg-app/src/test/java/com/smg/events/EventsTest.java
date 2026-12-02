package com.smg.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.smg.assessment.TestRuns;
import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import com.smg.orchestration.TaskSpec;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Outbox atomicity, task/run wiring, SSE replay and delivery, REST parity, permissions (PR-F036, AT-16). */
@SpringBootTest(classes = com.smg.app.SmgApplication.class, properties = {
    "spring.datasource.url=jdbc:h2:mem:events;MODE=Oracle;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EventsTest {
  static final AtomicLong PRIO = new AtomicLong(100_000);
  static final AtomicLong RUNS = new AtomicLong(70_000);
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final Pattern FRAME = Pattern.compile("(?s)id:(\\d+)\\nevent:(\\w+)\\ndata: (.*)\\n\\n");

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired DataSource ds;
  @Autowired PlatformTransactionManager tm;
  @Autowired JobService jobs;
  @Autowired TaskEngine engine;
  @Autowired EventService events;
  @Autowired EventStream bean;

  /** Records frames instead of writing to a response; can simulate a disconnected client. */
  static class Recorder extends SseEmitter {
    final List<String> sent = new ArrayList<>();
    IOException failWith;
    volatile int completed;

    Recorder() {
      super(0L);
    }

    @Override
    public void send(SseEventBuilder builder) throws IOException {
      if (failWith != null) {
        throw failWith;
      }
      StringBuilder frame = new StringBuilder();
      builder.build().forEach(d -> frame.append(d.getData()));
      sent.add(frame.toString());
    }

    @Override
    public void complete() {
      completed++;
      super.complete();
    }

    List<Long> ids() {
      return sent.stream().filter(f -> f.startsWith("id:")).map(f -> Long.parseLong(f.substring(3, f.indexOf('\n'))))
          .toList();
    }
  }

  static final class TestClock extends Clock {
    Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  static EventProperties props(int maxPerUser, int pageSize) {
    return new EventProperties(Duration.ofSeconds(15), Duration.ofMinutes(1), maxPerUser, pageSize,
        Duration.ofSeconds(10), 1);
  }

  /** Each test's tasks outrank every earlier leftover, so claimNext returns the test's own task. */
  static int prio() {
    return (int) (PRIO.incrementAndGet());
  }

  long run() {
    return TestRuns.create(jdbc, RUNS.incrementAndGet());
  }

  void insert(long run, String type) {
    jdbc.sql("INSERT INTO progress_event (run_id, event_type, state_json, created_at) VALUES (?, ?, '{\"n\":1}', ?)")
        .params(run, type, OffsetDateTime.now()).update();
  }

  List<String> states(long run) {
    return events.after(run, 0, 1000).stream().map(e -> e.type() + e.state()).toList();
  }

  static RequestPostProcessor viewer() {
    return user("viewer").authorities(() -> "VIEW_ASSESSMENTS");
  }

  // ---- outbox atomicity

  @Test
  void eventExistsIffTheTransactionCommits() {
    long run = run();
    jobs.submitOrAttach(run, new TaskSpec("T", "atomic" + run, 0, Set.of()));
    long before = events.after(run, 0, 1000).size();
    Outbox outbox = new Outbox(ds);
    TransactionTemplate tx = new TransactionTemplate(tm);
    assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
      outbox.publishRun(run, Outbox.RUN_CONTROL, "{}", OffsetDateTime.now());
      throw new IllegalStateException("boom");
    })).isInstanceOf(IllegalStateException.class);
    assertThat(events.after(run, 0, 1000)).hasSize((int) before);
    tx.executeWithoutResult(s -> outbox.publishRun(run, Outbox.RUN_CONTROL, "{}", OffsetDateTime.now()));
    assertThat(events.after(run, 0, 1000)).hasSize((int) before + 1);
  }

  @Test
  void rolledBackStateChangeLeavesNoTaskEvent() {
    long run = run();
    jobs.submitOrAttach(run, new TaskSpec("T", "rb" + run, prio(), Set.of()));
    long before = events.after(run, 0, 1000).size();
    Lease lease = engine.claimNext("w", Duration.ofMinutes(1)).orElseThrow();
    assertThat(events.after(run, 0, 1000)).hasSize((int) before + 1);
    new TransactionTemplate(tm).executeWithoutResult(s -> {
      jdbc.sql("UPDATE analysis_task SET state = 'FAILED_TERMINAL', lease_owner = NULL, lease_until = NULL, "
          + "last_error = 'x' WHERE id = ?").param(lease.taskId()).update();
      s.setRollbackOnly();
    });
    assertThat(events.after(run, 0, 1000)).hasSize((int) before + 1);
    engine.fail(lease, "done", false);
  }

  @Test
  void writingOutsideATransactionIsRejected() {
    assertThatThrownBy(() -> new Outbox(ds).publishRun(1, Outbox.RUN_CONTROL, "{}", OffsetDateTime.now()))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("transaction");
  }

  // ---- wiring

  @Test
  void taskLifecycleIsPublishedInOrderWithDependentsReleased() {
    long run = run();
    long a = jobs.submitOrAttach(run, new TaskSpec("T", "a" + run, prio(), Set.of())).taskId();
    jobs.submitOrAttach(run, new TaskSpec("T", "b" + run, prio(), Set.of(a)));
    Lease lease = engine.claimNext("w", Duration.ofMinutes(1)).orElseThrow();
    engine.start(lease);
    engine.beginValidation(lease);
    engine.complete(lease, "{}");
    assertThat(states(run)).containsExactly(
        "TASK_STATUS{\"taskId\":" + a + ",\"state\":\"READY\"}",
        "TASK_STATUS{\"taskId\":" + (a + 1) + ",\"state\":\"PENDING\"}",
        "TASK_STATUS{\"taskId\":" + a + ",\"state\":\"READY\"}", // attaching b re-announces its dependency
        "TASK_STATUS{\"taskId\":" + a + ",\"state\":\"LEASED\"}",
        "TASK_STATUS{\"taskId\":" + a + ",\"state\":\"RUNNING\"}",
        "TASK_STATUS{\"taskId\":" + a + ",\"state\":\"VALIDATING\"}",
        "TASK_STATUS{\"taskId\":" + a + ",\"state\":\"SUCCEEDED\"}",
        "TASK_STATUS{\"taskId\":" + (a + 1) + ",\"state\":\"READY\"}");
    Lease b = engine.claimNext("w", Duration.ofMinutes(1)).orElseThrow();
    engine.fail(b, "bad", false);
    assertThat(states(run)).last().isEqualTo("TASK_STATUS{\"taskId\":" + (a + 1) + ",\"state\":\"FAILED_TERMINAL\"}");
  }

  @Test
  void deferAndExpiredLeaseRecoveryArePublished() throws Exception {
    long run = run();
    long t = jobs.submitOrAttach(run, new TaskSpec("T", "d" + run, prio(), Set.of())).taskId();
    engine.defer(engine.claimNext("w", Duration.ofMinutes(1)).orElseThrow(), "paused", Duration.ofMillis(1));
    Thread.sleep(20);
    engine.claimNext("w", Duration.ofMillis(1)).orElseThrow();
    Thread.sleep(20);
    assertThat(engine.recoverExpiredLeases()).isEqualTo(1);
    assertThat(engine.recoverExpiredLeases()).isZero();
    assertThat(states(run)).containsSubsequence("TASK_STATUS{\"taskId\":" + t + ",\"state\":\"RETRY_WAIT\"}",
        "TASK_STATUS{\"taskId\":" + t + ",\"state\":\"LEASED\"}", "TASK_STATUS{\"taskId\":" + t + ",\"state\":\"READY\"}");
    assertThat(states(run)).last().isEqualTo("TASK_STATUS{\"taskId\":" + t + ",\"state\":\"READY\"}");
    engine.fail(engine.claimNext("w", Duration.ofMinutes(1)).orElseThrow(), "x", false);
  }

  @Test
  void runControlChangesArePublished() {
    long run = run();
    long t = jobs.submitOrAttach(run, new TaskSpec("T", "c" + run, prio(), Set.of())).taskId();
    engine.fail(engine.claimNext("w", Duration.ofMinutes(1)).orElseThrow(), "x", false);
    jobs.pause(run, "ops");
    jobs.resume(run, "ops");
    jobs.reprioritize(run, 5, "ops");
    jobs.retry(run, "ops");
    jobs.cancel(run, "ops");
    List<String> all = states(run);
    assertThat(all).containsSubsequence(
        "RUN_CONTROL{\"action\":\"PAUSE\",\"tasks\":1}", "RUN_CONTROL{\"action\":\"RESUME\",\"tasks\":1}",
        "RUN_CONTROL{\"action\":\"REPRIORITIZE\",\"tasks\":0}", "TASK_STATUS{\"taskId\":" + t + ",\"state\":\"READY\"}",
        "RUN_CONTROL{\"action\":\"RETRY\",\"tasks\":1}", "RUN_CONTROL{\"action\":\"CANCEL\",\"tasks\":1}");
  }

  // ---- SSE delivery

  @Test
  void replayStartsAfterLastEventIdAndThenStreamsNewEvents() {
    long run = run();
    long other = run();
    insert(run, "E1");
    insert(other, "NOISE");
    insert(run, "E2");
    insert(run, "E3");
    List<ProgressEvent> all = events.after(run, 0, 10);
    EventStream stream = new EventStream(events, props(5, 100), new TestClock(), Runnable::run);
    Recorder r = new Recorder();
    stream.subscribe("u", run, all.get(0).id(), r);
    assertThat(r.ids()).containsExactly(all.get(1).id(), all.get(2).id());
    assertThat(r.sent.get(0)).isEqualTo("id:" + all.get(1).id() + "\nevent:E2\ndata: {\"n\":1}\n\n");
    insert(run, "E4"); // another instance writes straight to the outbox
    stream.dispatch();
    assertThat(r.ids()).hasSize(3).last().isEqualTo(events.after(run, all.get(2).id(), 10).get(0).id());
    stream.dispatch();
    assertThat(r.ids()).hasSize(3);
  }

  @Test
  void withoutLastEventIdOnlyNewEventsAreSent() {
    long run = run();
    insert(run, "OLD");
    EventStream stream = new EventStream(events, props(5, 100), new TestClock(), Runnable::run);
    Recorder r = new Recorder();
    stream.subscribe("u", run, null, r);
    assertThat(r.sent).isEmpty();
    insert(run, "NEW");
    stream.dispatch();
    assertThat(r.sent).singleElement().asString().contains("event:NEW");
  }

  @Test
  void reconnectLosesNothingAndProcessingNeverWaitsForTheClient() {
    long run = run();
    EventStream stream = new EventStream(events, props(5, 100), new TestClock(), Runnable::run);
    Recorder first = new Recorder();
    stream.subscribe("u", run, null, first);
    insert(run, "E1");
    insert(run, "E2");
    stream.dispatch();
    first.failWith = new IOException("client gone");
    long lastSeen = first.ids().get(1);
    jobs.submitOrAttach(run, new TaskSpec("T", "r" + run, 0, Set.of())); // work continues with a dead client
    insert(run, "E3");
    stream.dispatch();
    assertThat(stream.subscribers()).isZero();
    assertThat(first.completed).isEqualTo(1);
    Recorder second = new Recorder();
    stream.subscribe("u", run, lastSeen, second);
    insert(run, "E4");
    stream.dispatch();
    List<Long> expected = events.after(run, lastSeen, 100).stream().map(ProgressEvent::id).toList();
    assertThat(expected).hasSize(3); // task READY, E3, E4
    assertThat(second.ids()).isEqualTo(expected);
  }

  @Test
  void largeBacklogsAreDrainedPageByPage() {
    long run = run();
    for (int i = 0; i < 5; i++) {
      insert(run, "E");
    }
    EventStream stream = new EventStream(events, props(5, 2), new TestClock(), Runnable::run);
    Recorder r = new Recorder();
    stream.subscribe("u", run, 0L, r);
    assertThat(r.ids()).hasSize(5);
    insert(run, "E");
    insert(run, "E");
    stream.dispatch(); // exactly one full page: the next (empty) page ends the loop
    assertThat(r.ids()).hasSize(7);
  }

  @Test
  void heartbeatsOnlyWhenIdleForTheInterval() {
    long run = run();
    TestClock clock = new TestClock();
    EventStream stream = new EventStream(events, props(5, 100), clock, Runnable::run);
    Recorder r = new Recorder();
    stream.subscribe("u", run, null, r);
    clock.now = clock.now.plusSeconds(14);
    stream.dispatch();
    assertThat(r.sent).isEmpty();
    clock.now = clock.now.plusSeconds(1);
    stream.dispatch();
    assertThat(r.sent).containsExactly(":heartbeat\n\n");
    stream.dispatch();
    assertThat(r.sent).hasSize(1);
    clock.now = clock.now.plusSeconds(10);
    insert(run, "E");
    stream.dispatch();
    clock.now = clock.now.plusSeconds(10); // 10s after the event, 20s after the heartbeat
    stream.dispatch();
    assertThat(r.sent).hasSize(2);
  }

  @Test
  void streamsPerUserAreBounded() {
    long run = run();
    EventStream stream = new EventStream(events, props(2, 100), new TestClock(), Runnable::run);
    stream.subscribe("u", run, null, new Recorder());
    stream.subscribe("u", run, null, new Recorder());
    stream.subscribe("v", run, null, new Recorder());
    assertThatThrownBy(() -> stream.subscribe("u", run, null, new Recorder()))
        .isInstanceOf(ResponseStatusException.class).hasMessageContaining("429");
    assertThat(stream.subscribers()).isEqualTo(3);
  }

  @Test
  void aClosedEmitterIsDroppedWithoutLeakingTheException() {
    long run = run();
    EventStream stream = new EventStream(events, props(5, 100), new TestClock(), Runnable::run);
    Recorder r = new Recorder();
    stream.subscribe("u", run, null, r);
    r.failWith = new IOException("x");
    insert(run, "E");
    stream.dispatch();
    assertThat(stream.subscribers()).isZero();
    stream.dispatch();
    assertThat(r.completed).isEqualTo(1);
  }

  @Test
  void defaultSubscribeUsesTheConfiguredTimeout() {
    EventStream stream = new EventStream(events, props(5, 100), new TestClock(), Runnable::run);
    assertThat(stream.subscribe("u", run(), null).getTimeout()).isEqualTo(60_000L);
    assertThat(stream.subscribers()).isEqualTo(1);
  }

  /** A client that stops reading: send blocks until released. */
  static final class Stuck extends Recorder {
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    volatile boolean block;

    @Override
    public void send(SseEventBuilder builder) throws IOException {
      if (block) {
        entered.countDown();
        try {
          release.await();
        } catch (InterruptedException e) {
          throw new IOException(e);
        }
      }
      super.send(builder);
    }
  }

  @Test
  void aStalledClientNeverBlocksTheSchedulerAndIsDroppedAfterTheSendTimeout() throws Exception {
    long run = run();
    TestClock clock = new TestClock();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    AtomicInteger submitted = new AtomicInteger();
    EventStream stream = new EventStream(events, props(5, 100), clock, r -> {
      submitted.incrementAndGet();
      pool.execute(r);
    });
    Stuck stuck = new Stuck();
    try {
      stream.subscribe("u", run, null, stuck);
      stuck.block = true;
      insert(run, "E1");
      Instant before = clock.instant();
      // inline dispatch would hang on the stuck send; the scheduler's other jobs must still run
      assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
        stream.dispatch();
        engine.recoverExpiredLeases();
      });
      assertThat(stuck.entered.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(submitted).hasValue(1);

      stream.dispatch(); // still sending: not queued again, not yet timed out
      clock.now = before.plusSeconds(9);
      stream.dispatch();
      assertThat(submitted).hasValue(1);
      assertThat(stream.subscribers()).isEqualTo(1);

      clock.now = before.plusSeconds(10);
      stream.dispatch();
      assertThat(stream.subscribers()).isZero();
      stuck.release.countDown();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (stuck.completed == 0 && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      assertThat(stuck.completed).isEqualTo(1);
    } finally {
      stuck.release.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void theDefaultSenderPoolUsesNamedDaemonThreads() throws Exception {
    long run = run();
    EventStream stream = new EventStream(events, props(5, 100));
    java.util.concurrent.atomic.AtomicReference<Thread> sender = new java.util.concurrent.atomic.AtomicReference<>();
    Recorder r = new Recorder() {
      @Override
      public void send(SseEventBuilder builder) throws IOException {
        sender.set(Thread.currentThread());
        super.send(builder);
      }
    };
    try {
      stream.subscribe("u", run, null, r);
      sender.set(null);
      insert(run, "E");
      stream.dispatch();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (sender.get() == null && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      assertThat(sender.get().getName()).isEqualTo("smg-sse");
      assertThat(sender.get().isDaemon()).isTrue();
    } finally {
      stream.close();
    }
  }

  @Test
  void aCompletedSendResetsTheStallClock() {
    long run = run();
    TestClock clock = new TestClock();
    EventStream stream = new EventStream(events, props(5, 100), clock, Runnable::run);
    stream.subscribe("u", run, null, new Recorder());
    insert(run, "E");
    stream.dispatch();
    clock.now = clock.now.plusSeconds(3600);
    stream.dispatch();
    assertThat(stream.subscribers()).isEqualTo(1);
  }

  @Test
  void closeStopsTheSenderPoolOnlyWhenOwnedAsAPool() {
    ExecutorService pool = Executors.newFixedThreadPool(1);
    new EventStream(events, props(5, 100), new TestClock(), pool).close();
    assertThat(pool.isShutdown()).isTrue();
    new EventStream(events, props(5, 100), new TestClock(), Runnable::run).close();
  }

  @Test
  void propertiesAreValidated() {
    assertThat(props(1, 1).pageSize()).isEqualTo(1);
    for (EventProperties bad : new EventProperties[0]) {
      assertThat(bad).isNull();
    }
    assertThatThrownBy(() -> new EventProperties(Duration.ZERO, Duration.ofSeconds(1), 1, 1, Duration.ofSeconds(1), 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new EventProperties(Duration.ofSeconds(1), Duration.ZERO, 1, 1, Duration.ofSeconds(1), 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new EventProperties(Duration.ofSeconds(1), Duration.ofSeconds(1), 0, 1, Duration.ofSeconds(1), 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new EventProperties(Duration.ofSeconds(1), Duration.ofSeconds(1), 1, 0, Duration.ofSeconds(1), 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new EventProperties(Duration.ofSeconds(1), Duration.ofSeconds(1), 1, 1, Duration.ZERO, 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new EventProperties(Duration.ofSeconds(1), Duration.ofSeconds(1), 1, 1, Duration.ofSeconds(1), 0))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ---- REST and controller wiring

  @Test
  void restPagingEqualsTheSseContentAndStatusIsASnapshot() throws Exception {
    long run = run();
    jobs.submitOrAttach(run, new TaskSpec("T", "p" + run, prio(), Set.of()));
    Lease lease = engine.claimNext("w", Duration.ofMinutes(1)).orElseThrow();
    engine.start(lease);
    jobs.pause(run, "ops");
    engine.fail(lease, "x", false);

    List<JsonNode> rest = new ArrayList<>();
    long after = 0;
    int pages = 0;
    while (true) {
      String body = mvc.perform(get("/api/v1/events").param("runId", "" + run).param("after", "" + after)
          .param("limit", "2").with(viewer())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
      JsonNode page = JSON.readTree(body);
      page.get("events").forEach(rest::add);
      assertThat(page.get("next").asLong()).isGreaterThanOrEqualTo(after);
      if (page.get("events").isEmpty()) {
        assertThat(page.get("next").asLong()).isEqualTo(after);
        break;
      }
      after = page.get("next").asLong();
      pages++;
    }
    assertThat(pages).isEqualTo(3);
    assertThat(rest).hasSize(5);

    Recorder r = new Recorder();
    new EventStream(events, props(5, 100), new TestClock(), Runnable::run).subscribe("u", run, 0L, r);
    assertThat(r.sent).hasSameSizeAs(rest);
    for (int i = 0; i < rest.size(); i++) {
      Matcher m = FRAME.matcher(r.sent.get(i));
      assertThat(m.matches()).isTrue();
      assertThat(Long.parseLong(m.group(1))).isEqualTo(rest.get(i).get("id").asLong());
      assertThat(m.group(2)).isEqualTo(rest.get(i).get("type").asString());
      assertThat(JSON.readTree(m.group(3))).isEqualTo(rest.get(i).get("state"));
      assertThat(rest.get(i).get("runId").asLong()).isEqualTo(run);
    }

    mvc.perform(get("/api/v1/runs/" + run + "/status").with(viewer())).andExpect(status().isOk())
        .andExpect(jsonPath("$.runId").value(run)).andExpect(jsonPath("$.paused").value(true))
        .andExpect(jsonPath("$.lastEventId").value(org.hamcrest.Matchers.greaterThanOrEqualTo(
            rest.get(4).get("id").asInt())))
        .andExpect(jsonPath("$.tasks.FAILED_TERMINAL").value(1));
  }

  @Test
  void restDefaultsPageFromTheStartAndStatusOfUnknownRunIs404() throws Exception {
    long run = run();
    insert(run, "E");
    mvc.perform(get("/api/v1/events").param("runId", "" + run).with(viewer())).andExpect(status().isOk())
        .andExpect(jsonPath("$.events.length()").value(1));
    mvc.perform(get("/api/v1/runs/" + RUNS.incrementAndGet() + "/status").with(viewer()))
        .andExpect(status().isNotFound());
    jobs.submitOrAttach(run, new TaskSpec("T", "s" + run, prio(), Set.of()));
    mvc.perform(get("/api/v1/runs/" + run + "/status").with(viewer())).andExpect(status().isOk())
        .andExpect(jsonPath("$.paused").value(false)).andExpect(jsonPath("$.tasks.READY").value(1));
  }

  @Test
  void inputIsValidated() throws Exception {
    mvc.perform(get("/api/v1/events").param("runId", "0").with(viewer())).andExpect(status().isBadRequest());
    mvc.perform(get("/api/v1/events").param("runId", "1").param("after", "-1").with(viewer()))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/api/v1/events").param("runId", "1").param("limit", "0").with(viewer()))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/api/v1/events").param("runId", "1").param("limit", "501").with(viewer()))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/api/v1/events").with(viewer())).andExpect(status().isBadRequest());
    mvc.perform(get("/api/v1/runs/0/status").with(viewer())).andExpect(status().isBadRequest());
    mvc.perform(get("/api/v1/events/stream").param("runId", "0").with(viewer())).andExpect(status().isBadRequest());
    mvc.perform(get("/api/v1/events/stream").param("runId", "1").header("Last-Event-ID", "abc").with(viewer()))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/api/v1/events/stream").param("runId", "1").header("Last-Event-ID", "-1").with(viewer()))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/api/v1/events/stream").param("runId", "1").param("after", "-1").with(viewer()))
        .andExpect(status().isBadRequest());
  }

  /** R7 #3: EventSource cannot send Last-Event-ID, so the page's cursor goes in {@code after}; the header wins. */
  @Test
  void sseResumesFromTheAfterCursorAndLastEventIdWins() throws Exception {
    long run = run();
    insert(run, "E1");
    insert(run, "E2");
    List<ProgressEvent> two = events.after(run, 0, 10);
    MvcResult after = mvc.perform(get("/api/v1/events/stream").param("runId", "" + run)
        .param("after", "" + two.get(0).id()).with(viewer())).andExpect(request().asyncStarted()).andReturn();
    assertThat(after.getResponse().getContentAsString()).contains("event:E2").doesNotContain("event:E1");
    MvcResult both = mvc.perform(get("/api/v1/events/stream").param("runId", "" + run).param("after", "0")
        .header("Last-Event-ID", "" + two.get(1).id()).with(viewer())).andExpect(request().asyncStarted()).andReturn();
    assertThat(both.getResponse().getContentAsString()).doesNotContain("event:E");
    for (MvcResult res : List.of(after, both)) {
      MockAsyncContext ctx = (MockAsyncContext) res.getRequest().getAsyncContext();
      for (AsyncListener l : List.copyOf(ctx.getListeners())) {
        l.onComplete(new AsyncEvent(ctx));
      }
    }
  }

  @Test
  void viewingRequiresTheViewAssessmentsPermission() throws Exception {
    RequestPostProcessor nobody = user("nobody").authorities(() -> "CONTROL_JOBS");
    for (String path : new String[] {"/api/v1/events?runId=1", "/api/v1/events/stream?runId=1",
        "/api/v1/runs/1/status"}) {
      mvc.perform(get(path).with(nobody)).andExpect(status().isForbidden());
      mvc.perform(get(path)).andExpect(status().is4xxClientError());
    }
  }

  @Test
  void sseEndpointReplaysFromLastEventIdAndCleansUpOnDisconnect() throws Exception {
    long run = run();
    insert(run, "E1");
    insert(run, "E2");
    long first = events.after(run, 0, 10).get(0).id();
    int before = bean.subscribers();
    MvcResult res = mvc.perform(get("/api/v1/events/stream").param("runId", "" + run)
        .header("Last-Event-ID", "" + first).with(viewer())).andExpect(request().asyncStarted()).andReturn();
    assertThat(res.getResponse().getContentAsString()).contains("event:E2").doesNotContain("event:E1");
    assertThat(bean.subscribers()).isEqualTo(before + 1);
    MockAsyncContext ctx = (MockAsyncContext) res.getRequest().getAsyncContext();
    AsyncEvent event = new AsyncEvent(ctx);
    for (AsyncListener l : List.copyOf(ctx.getListeners())) {
      l.onTimeout(event);
    }
    assertThat(res.getAsyncResult(1000)).isNull(); // a timeout completes the stream, it is not an error result
    for (AsyncListener l : List.copyOf(ctx.getListeners())) {
      l.onComplete(event); // the container completes the request after the timeout callbacks
    }
    assertThat(bean.subscribers()).isEqualTo(before);

    MvcResult second = mvc.perform(get("/api/v1/events/stream").param("runId", "" + run).with(viewer()))
        .andExpect(request().asyncStarted()).andReturn();
    assertThat(bean.subscribers()).isEqualTo(before + 1);
    MockAsyncContext ctx2 = (MockAsyncContext) second.getRequest().getAsyncContext();
    AsyncEvent failed = new AsyncEvent(ctx2, new IOException("reset"));
    for (AsyncListener l : List.copyOf(ctx2.getListeners())) {
      l.onError(failed);
    }
    assertThat(bean.subscribers()).isEqualTo(before);
  }
}
