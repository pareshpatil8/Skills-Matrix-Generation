package com.smg.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.smg.assessment.TestRuns;
import com.smg.audit.AuditService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** PR-F014 deduplication and PR-F015 run-level controls against a migrated H2 (or Oracle, see TestDb). */
class JobServiceTest {
  static final Duration LEASE = Duration.ofMinutes(5);

  TestDb db;
  TaskEngine engine;
  AuditService audit;
  JobService jobs;

  @BeforeEach
  void setUp() {
    db = new TestDb();
    db.clock.now = java.time.Instant.now();
    engine = db.engine();
    audit = mock(AuditService.class);
    jobs = jobs(engine);
    for (long run = 1; run <= 8; run++) {
      TestRuns.create(db.jdbc, run);
    }
  }

  @AfterEach
  void tearDown() {
    db.close();
  }

  JobService jobs(TaskEngine e) {
    return new JobService(db.ds, new DataSourceTransactionManager(db.ds), e, audit, db.clock);
  }

  static TaskSpec spec(String fp) {
    return new TaskSpec("EXTRACT", fp, 0, Set.of());
  }

  long submit(long run, String fp) {
    return jobs.submitOrAttach(run, spec(fp)).taskId();
  }

  long count(String sql) {
    return db.jdbc.sql(sql).query(Long.class).single();
  }

  String subscriber(long task, long run) {
    return db.jdbc.sql("SELECT status FROM task_subscriber WHERE task_id = ? AND run_id = ?").params(task, run)
        .query(String.class).single();
  }

  // ---- spec ------------------------------------------------------------------------------------------------

  /** The attachment joins the caller's transaction: it commits or rolls back with it, and needs one. */
  @Test
  void attachInTransactionJoinsTheCallersTransaction() {
    submit(1, "seed");
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(db.ds));
    tx.executeWithoutResult(s -> {
      jobs.attachInTransaction(1, spec("rolled-back"));
      s.setRollbackOnly();
    });
    assertThat(count("SELECT COUNT(*) FROM analysis_task WHERE compatibility_fingerprint = 'rolled-back'")).isZero();
    JobService.Attachment a = tx.execute(s -> jobs.attachInTransaction(1, spec("kept")));
    assertThat(a.created()).isTrue();
    assertThat(count("SELECT COUNT(*) FROM task_subscriber s JOIN analysis_task t ON t.id = s.task_id "
        + "WHERE s.run_id = 1 AND t.compatibility_fingerprint = 'kept' AND t.id = " + a.taskId())).isOne();
    assertThatThrownBy(() -> jobs.attachInTransaction(1, spec("no-tx"))).isInstanceOf(IllegalStateException.class);
    assertThat(count("SELECT COUNT(*) FROM analysis_task WHERE compatibility_fingerprint = 'no-tx'")).isZero();
  }

  @Test
  void specValidatesAndCopiesDependencies() {
    assertThatThrownBy(() -> new TaskSpec(" ", "fp", 0, Set.of())).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new TaskSpec("T".repeat(65), "fp", 0, Set.of()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new TaskSpec("T", "", 0, Set.of())).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new TaskSpec("T", "f".repeat(129), 0, Set.of()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(new TaskSpec("T".repeat(64), "f".repeat(128), 0, Set.of(1L)).dependsOn()).containsExactly(1L);
  }

  // ---- dedupe ----------------------------------------------------------------------------------------------

  @Test
  void secondRunAttachesToTheSameTask() {
    JobService.Attachment first = jobs.submitOrAttach(1, new TaskSpec("EXTRACT", "fp", 5, Set.of()));
    JobService.Attachment second = jobs.submitOrAttach(2, spec("fp"));
    JobService.Attachment again = jobs.submitOrAttach(2, spec("fp"));
    assertThat(first.created()).isTrue();
    assertThat(second).isEqualTo(new JobService.Attachment(first.taskId(), false));
    assertThat(again).isEqualTo(second);
    assertThat(count("SELECT COUNT(*) FROM analysis_task")).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM task_subscriber")).isEqualTo(2);
    assertThat(db.jdbc.sql("SELECT priority FROM analysis_task").query(Integer.class).single()).isEqualTo(5);
  }

  @Test
  void attachesToSucceededAndFailedTasksWithoutRequeueing() {
    long done = submit(1, "done");
    long failed = submit(1, "failed");
    Lease l1 = engine.claimNext("w", LEASE).orElseThrow();
    engine.start(l1);
    engine.beginValidation(l1);
    engine.complete(l1, "{}");
    Lease l2 = engine.claimNext("w", LEASE).orElseThrow();
    engine.fail(l2, "boom", false);

    assertThat(jobs.submitOrAttach(2, spec("done")).created()).isFalse();
    assertThat(jobs.submitOrAttach(2, spec("failed")).created()).isFalse();
    assertThat(db.state(done)).isEqualTo("SUCCEEDED");
    assertThat(db.state(failed)).isEqualTo("FAILED_TERMINAL");
  }

  @Test
  void unknownDependencyIsRejectedAndNothingIsAttached() {
    assertThatThrownBy(() -> jobs.submitOrAttach(1, new TaskSpec("T", "fp", 0, Set.of(999L))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(count("SELECT COUNT(*) FROM task_subscriber")).isZero();
  }

  @Test
  void concurrentSubmitsOfOneFingerprintCreateExactlyOneTask() throws Exception {
    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CyclicBarrier go = new CyclicBarrier(threads);
    List<Future<JobService.Attachment>> results = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      long run = i + 1;
      results.add(pool.submit(() -> {
        go.await();
        return jobs.submitOrAttach(run, spec("shared"));
      }));
    }
    List<JobService.Attachment> all = new ArrayList<>();
    for (Future<JobService.Attachment> f : results) {
      all.add(f.get(60, TimeUnit.SECONDS));
    }
    pool.shutdown();
    assertThat(count("SELECT COUNT(*) FROM analysis_task")).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM task_subscriber WHERE status = 'ACTIVE'")).isEqualTo(threads);
    assertThat(all.stream().map(JobService.Attachment::taskId).distinct()).hasSize(1);
    assertThat(all.stream().filter(JobService.Attachment::created)).hasSize(1);
  }

  @Test
  void lostInsertRaceRetriesAsAttach() {
    TaskEngine racing = spy(engine);
    AtomicBoolean rival = new AtomicBoolean(true);
    doAnswer(inv -> {
      if (rival.getAndSet(false)) { // a concurrent submit commits the same fingerprint just before our insert
        // another thread = another connection (ours is bound to the open transaction)
        CompletableFuture.runAsync(() -> db.jdbc.sql("INSERT INTO analysis_task (compatibility_fingerprint, "
            + "task_type, state, max_attempts) VALUES ('raced', 'EXTRACT', 'READY', 3)").update()).join();
      }
      return inv.callRealMethod();
    }).when(racing).create(anyString(), anyString(), anyInt(), anySet());

    JobService.Attachment result = jobs(racing).submitOrAttach(1, spec("raced"));

    assertThat(result.created()).isFalse();
    assertThat(count("SELECT COUNT(*) FROM analysis_task")).isEqualTo(1);
    assertThat(subscriber(result.taskId(), 1)).isEqualTo("ACTIVE");
  }

  @Test
  void attachWaitsWhileAnotherTransactionHoldsTheRunLock() throws Exception {
    submit(1, "a");
    TransactionTemplate other = new TransactionTemplate(new DataSourceTransactionManager(db.ds));
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    Future<?> holder = pool.submit(() -> other.executeWithoutResult(s -> {
      db.jdbc.sql("SELECT run_id FROM run_control WHERE run_id = 1 FOR UPDATE").query(Long.class).single();
      locked.countDown();
      try {
        release.await();
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
    }));
    locked.await();
    Future<JobService.Attachment> attach = pool.submit(() -> jobs.submitOrAttach(1, spec("b")));

    assertThatThrownBy(() -> attach.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
    release.countDown();
    assertThat(attach.get(30, TimeUnit.SECONDS).created()).isTrue();
    holder.get(30, TimeUnit.SECONDS);
    pool.shutdown();
  }

  // ---- cancel ----------------------------------------------------------------------------------------------

  @Test
  void cancellingOneRunKeepsASharedTaskUntilTheLastSubscriberLeaves() {
    long shared = submit(1, "shared");
    submit(2, "shared");
    long mine = submit(1, "mine");

    assertThat(jobs.cancel(1, "alice")).isEqualTo(1);
    assertThat(db.state(shared)).isEqualTo("READY");
    assertThat(db.state(mine)).isEqualTo("CANCELED");
    assertThat(subscriber(shared, 1)).isEqualTo("CANCELLED");
    assertThat(subscriber(shared, 2)).isEqualTo("ACTIVE");

    assertThat(jobs.cancel(2, "alice")).isEqualTo(1);
    assertThat(db.state(shared)).isEqualTo("CANCELED");
    verify(audit).record(AuditService.Category.JOB_CONTROL, "CANCEL", AuditService.Outcome.SUCCESS, "alice", "RUN",
        "2", "tasks=1");
  }

  @Test
  void cancelStopsALeasedTaskAndFencesItsHolderButLeavesFinishedTasksAlone() {
    long running = submit(1, "running");
    long done = submit(1, "done");
    long failed = submit(1, "failed");
    Lease lease = engine.claimNext("w", LEASE).orElseThrow();
    assertThat(lease.taskId()).isEqualTo(running);
    Lease l2 = engine.claimNext("w", LEASE).orElseThrow();
    engine.start(l2);
    engine.beginValidation(l2);
    engine.complete(l2, "{}");
    Lease l3 = engine.claimNext("w", LEASE).orElseThrow();
    engine.fail(l3, "boom", false);

    assertThat(jobs.cancel(1, "alice")).isEqualTo(1);

    assertThat(db.state(running)).isEqualTo("CANCELED");
    assertThat(db.state(done)).isEqualTo("SUCCEEDED");
    assertThat(db.state(failed)).isEqualTo("FAILED_TERMINAL");
    assertThatThrownBy(() -> engine.heartbeat(lease)).isInstanceOf(LeaseLostException.class);
  }

  @Test
  void concurrentCancelOfTwoRunsSharingTasksCancelsEveryTask() throws Exception {
    List<Long> ids = new ArrayList<>();
    for (int i = 0; i < 30; i++) {
      ids.add(submit(1, "t" + i));
      submit(2, "t" + i);
    }
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CyclicBarrier go = new CyclicBarrier(2);
    Future<Integer> a = pool.submit(() -> {
      go.await();
      return jobs.cancel(1, "a");
    });
    Future<Integer> b = pool.submit(() -> {
      go.await();
      return jobs.cancel(2, "b");
    });
    int cancelled = a.get(60, TimeUnit.SECONDS) + b.get(60, TimeUnit.SECONDS);
    pool.shutdown();
    assertThat(cancelled).isEqualTo(30);
    assertThat(count("SELECT COUNT(*) FROM analysis_task WHERE state = 'CANCELED'")).isEqualTo(30);
  }

  @Test
  void cancelledTaskIsRevivedBySubmitAndReactivatesTheSubscription() {
    long dep = submit(1, "dep");
    long task = jobs.submitOrAttach(1, new TaskSpec("T", "child", 0, Set.of(dep))).taskId();
    jobs.cancel(1, "alice");

    // dep first (as T23 does): revived READY, then child waits for it again
    assertThat(jobs.submitOrAttach(1, spec("dep")).created()).isFalse();
    assertThat(jobs.submitOrAttach(1, new TaskSpec("T", "child", 0, Set.of(dep))).taskId()).isEqualTo(task);
    assertThat(db.state(dep)).isEqualTo("READY");
    assertThat(db.state(task)).isEqualTo("PENDING");
    assertThat(db.jdbc.sql("SELECT pending_deps FROM analysis_task WHERE id = ?").param(task).query(Integer.class)
        .single()).isEqualTo(1);
    assertThat(subscriber(task, 1)).isEqualTo("ACTIVE");
    Lease l = engine.claimNext("w", LEASE).orElseThrow();
    engine.start(l);
    engine.beginValidation(l);
    engine.complete(l, "{}");
    assertThat(db.state(task)).isEqualTo("READY");
  }

  @Test
  void cancelledTaskWithFinishedDependenciesIsRevivedReady() {
    long dep = submit(1, "dep");
    Lease l = engine.claimNext("w", LEASE).orElseThrow();
    engine.start(l);
    engine.beginValidation(l);
    engine.complete(l, "{}");
    long task = jobs.submitOrAttach(1, new TaskSpec("T", "child", 0, Set.of(dep))).taskId();
    jobs.cancel(1, "alice");
    assertThat(db.state(task)).isEqualTo("CANCELED");

    assertThat(jobs.submitOrAttach(2, new TaskSpec("T", "child", 0, Set.of(dep))).created()).isFalse();
    assertThat(db.state(task)).isEqualTo("READY");
  }

  // ---- dependency invariant --------------------------------------------------------------------------------

  TaskSpec child(String fp, long... deps) {
    return new TaskSpec("T", fp, 0, java.util.Arrays.stream(deps).boxed().collect(java.util.stream.Collectors.toSet()));
  }

  @Test
  void sharedDependencySurvivesUntilEveryDependentRunIsCancelled() {
    long d = submit(1, "d");
    submit(2, "d");
    long x = jobs.submitOrAttach(2, child("x", d)).taskId();

    assertThat(jobs.cancel(1, "alice")).isZero();
    assertThat(db.state(d)).isEqualTo("READY");
    assertThat(db.state(x)).isEqualTo("PENDING");

    assertThat(jobs.cancel(2, "alice")).isEqualTo(2);
    assertThat(db.state(d)).isEqualTo("CANCELED");
    assertThat(db.state(x)).isEqualTo("CANCELED");
  }

  @Test
  void attachingToADependentAlsoSubscribesToItsTransitiveDependencies() {
    long d = submit(1, "d");
    long x = jobs.submitOrAttach(1, child("x", d)).taskId();
    long e = jobs.submitOrAttach(1, child("e", x, d)).taskId(); // diamond: d reachable twice

    assertThat(jobs.submitOrAttach(2, child("e", x, d)).taskId()).isEqualTo(e);
    for (long t : new long[] {d, x, e}) {
      assertThat(subscriber(t, 2)).isEqualTo("ACTIVE");
    }
    assertThat(jobs.cancel(1, "alice")).isZero();
    assertThat(db.state(d)).isEqualTo("READY");
    assertThat(jobs.cancel(2, "alice")).isEqualTo(3);
  }

  @Test
  void newDependentSubscribesTheRunToItsDependencies() {
    long d = submit(1, "d");
    jobs.cancel(1, "alice");
    long x = jobs.submitOrAttach(2, child("x", d)).taskId(); // d is cancelled: revived for the new dependent
    assertThat(db.state(d)).isEqualTo("READY");
    assertThat(subscriber(d, 2)).isEqualTo("ACTIVE");
    assertThat(db.state(x)).isEqualTo("PENDING");
  }

  @Test
  void dependentLeftWaitingOnACancelledTaskIsFailedTransitivelyAndRevivedOnResubmit() {
    long d = submit(1, "d");
    long x = engine.create("x", "T", 0, Set.of(d)); // created outside the sharing API: no subscriber
    long y = engine.create("y", "T", 0, Set.of(x));

    assertThat(jobs.cancel(1, "alice")).isEqualTo(1);
    for (long t : new long[] {x, y}) {
      assertThat(db.state(t)).isEqualTo("FAILED_TERMINAL");
      assertThat(db.jdbc.sql("SELECT last_error FROM analysis_task WHERE id = ?").param(t).query(String.class)
          .single()).isEqualTo("DEPENDENCY_CANCELLED");
    }

    jobs.submitOrAttach(2, child("y", x));
    assertThat(db.state(d)).isEqualTo("READY");
    assertThat(db.state(x)).isEqualTo("PENDING");
    assertThat(db.state(y)).isEqualTo("PENDING");
    assertThat(db.jdbc.sql("SELECT last_error FROM analysis_task WHERE id = ?").param(x).query(String.class)
        .optional()).isEmpty();
  }

  @Test
  void operatorRetryDoesNotRequeueDependencyCancelledTasks() {
    long d = submit(1, "d");
    long x = engine.create("x", "T", 0, Set.of(d));
    jobs.cancel(1, "alice");
    db.jdbc.sql("INSERT INTO task_subscriber (task_id, run_id, status) VALUES (?, 1, 'ACTIVE')").param(x).update();
    assertThat(jobs.retry(1, "alice")).isZero();
    assertThat(db.state(x)).isEqualTo("FAILED_TERMINAL");
  }

  List<String> events(long run) {
    return db.jdbc.sql("SELECT state_json FROM progress_event WHERE run_id = ? AND event_type = 'TASK_STATUS' "
        + "ORDER BY id").param(run).query(String.class).list();
  }

  String lastError(long id) {
    return db.jdbc.sql("SELECT last_error FROM analysis_task WHERE id = ?").param(id).query(String.class).single();
  }

  @Test
  void dependentsOfATaskThatFailedForGoodFailTransitivelyWithEventsAndRetryRevivesThem() {
    long d = submit(1, "d");
    long x = jobs.submitOrAttach(1, child("x", d)).taskId();
    long y = jobs.submitOrAttach(1, child("y", x)).taskId();
    engine.fail(engine.claimNext("w", LEASE).orElseThrow(), "boom", false);

    for (long t : new long[] {x, y}) {
      assertThat(db.state(t)).isEqualTo("FAILED_TERMINAL");
      assertThat(lastError(t)).isEqualTo("DEPENDENCY_FAILED");
      assertThat(events(1)).contains("{\"taskId\":" + t + ",\"state\":\"FAILED_TERMINAL\"}");
    }
    assertThat(jobs.retry(1, "alice")).isEqualTo(1); // only d: its dependents are not requeued on their own
    assertThat(db.state(d)).isEqualTo("READY");
    assertThat(db.state(x)).isEqualTo("PENDING");
    assertThat(db.state(y)).isEqualTo("PENDING");
    assertThat(events(1)).contains("{\"taskId\":" + y + ",\"state\":\"PENDING\"}");
    assertThat(db.jdbc.sql("SELECT pending_deps FROM analysis_task WHERE id = ?").param(y).query(Integer.class)
        .single()).isEqualTo(1);
    Lease l = engine.claimNext("w", LEASE).orElseThrow();
    engine.start(l);
    engine.beginValidation(l);
    engine.complete(l, "{}");
    assertThat(db.state(x)).isEqualTo("READY");
  }

  @Test
  void aRetryableFailurePublishesTheTaskStateWithoutTouchingDependents() {
    long d = submit(1, "d");
    long x = jobs.submitOrAttach(1, child("x", d)).taskId();
    engine.fail(engine.claimNext("w", LEASE).orElseThrow(), "flaky", true);
    assertThat(events(1)).last().isEqualTo("{\"taskId\":" + d + ",\"state\":\"RETRY_WAIT\"}");
    assertThat(db.state(x)).isEqualTo("PENDING");
  }

  @Test
  void aDependentStaysFailedWhileOneOfItsParentsStillFails() {
    long a = submit(1, "a");
    long b = submit(1, "b");
    long x = jobs.submitOrAttach(1, child("x", a, b)).taskId();
    engine.fail(engine.claimNext("w", LEASE).orElseThrow(), "boom", false);
    engine.fail(engine.claimNext("w", LEASE).orElseThrow(), "boom", false);
    assertThat(db.state(x)).isEqualTo("FAILED_TERMINAL");
    db.jdbc.sql("UPDATE analysis_task SET manual_retries = ? WHERE id = ?").params(JobService.MAX_MANUAL_RETRIES, b)
        .update();
    assertThat(jobs.retry(1, "alice")).isEqualTo(1); // a is requeued, b is out of retries
    assertThat(db.state(x)).isEqualTo("FAILED_TERMINAL");
    assertThat(lastError(x)).isEqualTo("DEPENDENCY_FAILED");
  }

  @Test
  void expiredLeaseWithNoBudgetFailsDependentsToo() {
    long d = submit(1, "d");
    long x = jobs.submitOrAttach(1, child("x", d)).taskId();
    db.jdbc.sql("UPDATE analysis_task SET max_attempts = 1 WHERE id = ?").param(d).update();
    engine.claimNext("w", LEASE).orElseThrow();
    db.clock.advance(LEASE.plusSeconds(1));
    assertThat(engine.recoverExpiredLeases()).isEqualTo(1);
    assertThat(db.state(x)).isEqualTo("FAILED_TERMINAL");
    assertThat(events(1)).contains("{\"taskId\":" + x + ",\"state\":\"FAILED_TERMINAL\"}");
  }

  @Test
  void cancelPublishesTaskEventsForItsTasksAndForOrphansOfOtherRuns() {
    long d = submit(1, "d");
    long x = engine.create("x", "T", 0, Set.of(d));
    db.jdbc.sql("INSERT INTO task_subscriber (task_id, run_id, status) VALUES (?, 2, 'ACTIVE')").param(x).update();
    db.clock.advance(Duration.ofSeconds(1));
    jobs.cancel(1, "alice");
    assertThat(events(1)).last().isEqualTo("{\"taskId\":" + d + ",\"state\":\"CANCELED\"}");
    assertThat(events(2)).last().isEqualTo("{\"taskId\":" + x + ",\"state\":\"FAILED_TERMINAL\"}");
  }

  // ---- pause / resume --------------------------------------------------------------------------------------

  @Test
  void pausedRunTasksAreNotClaimedUntilResumed() {
    long task = submit(1, "t");
    assertThat(jobs.pause(1, "alice")).isEqualTo(1);
    assertThat(engine.claimNext("w", LEASE)).isEmpty();

    assertThat(jobs.resume(1, "alice")).isEqualTo(1);
    assertThat(engine.claimNext("w", LEASE).orElseThrow().taskId()).isEqualTo(task);
    verify(audit).record(AuditService.Category.JOB_CONTROL, "PAUSE", AuditService.Outcome.SUCCESS, "alice", "RUN",
        "1", "tasks=1");
    verify(audit).record(AuditService.Category.JOB_CONTROL, "RESUME", AuditService.Outcome.SUCCESS, "alice", "RUN",
        "1", "tasks=1");
  }

  @Test
  void sharedTaskStaysClaimableWhileAnyActiveSubscriberRunIsNotPaused() {
    submit(1, "shared");
    submit(2, "shared");
    jobs.pause(1, "alice");
    Lease lease = engine.claimNext("w", LEASE).orElseThrow();
    engine.fail(lease, "retry me", true); // RETRY_WAIT, claimable again once backoff ends
    db.clock.advance(Duration.ofHours(1));

    jobs.pause(2, "alice");
    assertThat(engine.claimNext("w", LEASE)).isEmpty();

    jobs.cancel(2, "alice"); // a cancelled subscriber no longer keeps the task alive; run 1 is still paused
    assertThat(engine.claimNext("w", LEASE)).isEmpty();
  }

  @Test
  void pausingDoesNotTakeAwayALeaseAlreadyHeld() {
    submit(1, "t");
    Lease lease = engine.claimNext("w", LEASE).orElseThrow();
    jobs.pause(1, "alice");
    engine.start(lease);
    engine.beginValidation(lease);
    engine.complete(lease, "{}");
    assertThat(db.state(lease.taskId())).isEqualTo("SUCCEEDED");
  }

  // ---- retry / reprioritize --------------------------------------------------------------------------------

  @Test
  void retryRequeuesFailedTasksWithinTheOperatorBound() {
    long task = submit(1, "t");
    long other = submit(2, "other");
    for (int round = 1; round <= JobService.MAX_MANUAL_RETRIES; round++) {
      Lease l = engine.claimNext("w", LEASE).orElseThrow();
      assertThat(l.taskId()).isEqualTo(task);
      engine.fail(l, "boom", false);
      assertThat(jobs.retry(1, "alice")).isEqualTo(1);
      assertThat(db.state(task)).isEqualTo("READY");
      assertThat(db.jdbc.sql("SELECT attempt_count FROM analysis_task WHERE id = ?").param(task)
          .query(Integer.class).single()).isZero();
    }
    Lease l = engine.claimNext("w", LEASE).orElseThrow();
    engine.fail(l, "boom", false);
    assertThat(jobs.retry(1, "alice")).isZero();
    assertThat(db.state(task)).isEqualTo("FAILED_TERMINAL");
    assertThat(db.state(other)).isEqualTo("READY"); // other runs' tasks are never touched
  }

  @Test
  void retryIgnoresTasksThatDidNotFail() {
    submit(1, "t");
    assertThat(jobs.retry(1, "alice")).isZero();
  }

  @Test
  void reprioritizeChangesClaimOrderOfUnclaimedTasksOnly() {
    long low = submit(1, "low");
    long high = submit(2, "high");
    long dep = jobs.submitOrAttach(1, new TaskSpec("T", "child", 0, Set.of(low))).taskId();
    Lease first = engine.claimNext("w", LEASE).orElseThrow();
    assertThat(first.taskId()).isEqualTo(low); // equal priority: oldest first

    assertThat(jobs.reprioritize(1, 50, "alice")).isEqualTo(1); // only "child": low is leased
    assertThat(db.jdbc.sql("SELECT priority FROM analysis_task WHERE id = ?").param(dep).query(Integer.class)
        .single()).isEqualTo(50);
    assertThat(db.jdbc.sql("SELECT priority FROM analysis_task WHERE id = ?").param(low).query(Integer.class)
        .single()).isZero();
    assertThat(jobs.reprioritize(2, 10, "alice")).isEqualTo(1);
    assertThat(engine.claimNext("w", LEASE).orElseThrow().taskId()).isEqualTo(high);
  }

  @Test
  void reprioritizeReordersTheQueue() {
    long a = submit(1, "a");
    long b = submit(2, "b");
    jobs.reprioritize(2, 7, "alice");
    assertThat(engine.claimNext("w", LEASE).orElseThrow().taskId()).isEqualTo(b);
    assertThat(engine.claimNext("w", LEASE).orElseThrow().taskId()).isEqualTo(a);
  }

  // ---- unknown run -----------------------------------------------------------------------------------------

  @Test
  void everyControlOnAnUnknownRunFailsAndIsAudited() {
    List<Runnable> controls = List.of(() -> jobs.pause(9, "bob"), () -> jobs.resume(9, "bob"),
        () -> jobs.cancel(9, "bob"), () -> jobs.retry(9, "bob"), () -> jobs.reprioritize(9, 1, "bob"));
    for (Runnable control : controls) {
      assertThatThrownBy(control::run).isInstanceOf(RunNotFoundException.class).hasMessageContaining("9");
    }
    for (String action : List.of("PAUSE", "RESUME", "CANCEL", "RETRY", "REPRIORITIZE")) {
      verify(audit).record(AuditService.Category.JOB_CONTROL, action, AuditService.Outcome.FAILURE, "bob", "RUN", "9",
          "run not found");
    }
    // R3 #5: submits do not register unknown runs either; only run start creates run rows.
    assertThatThrownBy(() -> submit(9, "fp")).isInstanceOf(RunNotFoundException.class);
    assertThat(count("SELECT COUNT(*) FROM run_control WHERE run_id = 9")).isZero();
    assertThat(count("SELECT COUNT(*) FROM analysis_task")).isZero();
  }
}
