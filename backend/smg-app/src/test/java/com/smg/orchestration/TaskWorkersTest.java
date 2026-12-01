package com.smg.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** Dispatcher routing, heartbeat, throttling, graceful shutdown (PR-F013, F044). Real threads, real H2, real clock. */
class TaskWorkersTest {
  static final Duration LEASE = Duration.ofMillis(600);
  static final String WORKER_THREADS = "smg-worker-test-node-";
  static final WorkerProperties PROPS = props(2, Duration.ofSeconds(5));

  final TestDb db = new TestDb();
  final TaskEngine engine = engine(db);
  final AtomicReference<Throttle.Load> load = new AtomicReference<>(new Throttle.Load(0, 0));
  final Throttle throttle = new Throttle(PROPS, load::get);
  final ExecutorService bg = Executors.newCachedThreadPool();
  TaskWorkers workers;

  static WorkerProperties props(int n, Duration shutdown) {
    return new WorkerProperties(n, LEASE, Duration.ofMillis(30), shutdown, 0.8, 0.8);
  }

  static TaskEngine engine(TestDb db) {
    return new TaskEngine(db.ds, new DataSourceTransactionManager(db.ds), TestDb.PROPS, Clock.systemUTC());
  }

  @AfterEach
  void cleanUp() {
    if (workers != null) {
      workers.stop();
    }
    bg.shutdownNow();
    db.close();
  }

  /** Handler that records leases and runs {@code action}; default action completes the task. */
  final class Fake implements TaskHandler {
    final String type;
    final List<Lease> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
    Consumer<Lease> action = Fake.this::complete;

    Fake(String type) {
      this.type = type;
    }

    @Override
    public String taskType() {
      return type;
    }

    @Override
    public void run(Lease lease) {
      seen.add(lease);
      action.accept(lease);
    }

    void complete(Lease lease) {
      engine.start(lease);
      engine.beginValidation(lease);
      engine.complete(lease, "{}");
    }
  }

  TaskWorkers workers(Fake... handlers) {
    workers = new TaskWorkers(engine, List.of(handlers), throttle, PROPS, "test-node");
    return workers;
  }

  long task(String fingerprint, String type) {
    return engine.create(fingerprint, type, 0, Set.of());
  }

  String lastError(long id) {
    return db.jdbc.sql("SELECT last_error FROM analysis_task WHERE id = ?").param(id).query(String.class).single();
  }

  void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (!condition.getAsBoolean()) {
      assertThat(System.nanoTime()).as("condition not met in time").isLessThan(deadline);
      Thread.sleep(10);
    }
  }

  static void block(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  static Set<String> threads(String prefix) {
    return Thread.getAllStackTraces().keySet().stream().filter(Thread::isAlive).map(Thread::getName)
        .filter(n -> n.startsWith(prefix)).collect(Collectors.toSet());
  }

  @Test
  void routesEachTaskToTheHandlerOfItsType() {
    Fake a = new Fake("A");
    Fake b = new Fake("B");
    long ta = task("a", "A");
    long tb = task("b", "B");
    TaskWorkers w = workers(a, b);

    assertThat(w.runOnce("w")).isTrue();
    assertThat(w.runOnce("w")).isTrue();

    assertThat(a.seen).extracting(Lease::taskId).containsExactly(ta);
    assertThat(b.seen).extracting(Lease::taskId).containsExactly(tb);
    assertThat(db.state(ta)).isEqualTo("SUCCEEDED");
    assertThat(db.state(tb)).isEqualTo("SUCCEEDED");
    assertThat(w.runOnce("w")).isFalse();
  }

  @Test
  void unknownTaskTypeFailsTerminallyAndIsNotRetried() {
    long id = task("m", "MYSTERY");
    TaskWorkers w = workers(new Fake("A"));

    assertThat(w.runOnce("w")).isTrue();

    assertThat(db.state(id)).isEqualTo("FAILED_TERMINAL");
    assertThat(lastError(id)).isEqualTo("no handler for task type MYSTERY");
    assertThat(w.runOnce("w")).isFalse();
    assertThat(db.jdbc.sql("SELECT attempt_count FROM analysis_task WHERE id = ?").param(id).query(Integer.class)
        .single()).isEqualTo(1);
  }

  @Test
  void duplicateHandlersForOneTypeAreRejected() {
    assertThatThrownBy(() -> workers(new Fake("A"), new Fake("A"))).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("A");
  }

  @Test
  void escapedExceptionBecomesARetryableFailure() {
    Fake a = new Fake("A");
    a.action = l -> {
      throw new IllegalStateException("boom");
    };
    long id = task("a", "A");

    assertThat(workers(a).runOnce("w")).isTrue();

    assertThat(db.state(id)).isEqualTo("RETRY_WAIT");
    assertThat(lastError(id)).isEqualTo("java.lang.IllegalStateException: boom");
  }

  @Test
  void handlerThatAlreadySettledTheTaskIsNotOverwritten() {
    Fake a = new Fake("A");
    a.action = l -> {
      engine.fail(l, "own failure", false);
      throw new IllegalStateException("late");
    };
    long id = task("a", "A");
    try (LogCapture logs = new LogCapture()) {
      assertThat(workers(a).runOnce("w")).isTrue();
      assertThat(logs.text()).contains("WARN task " + id + " already settled or lease lost: "
          + "java.lang.IllegalStateException: late");
    }
    assertThat(db.state(id)).isEqualTo("FAILED_TERMINAL");
    assertThat(lastError(id)).isEqualTo("own failure");
  }

  @Test
  void throttleEngagesAndReleases() {
    Fake a = new Fake("A");
    long id = task("a", "A");
    TaskWorkers w = workers(a);

    load.set(new Throttle.Load(0.9, 0));
    assertThat(w.runOnce("w")).isFalse();
    assertThat(db.state(id)).isEqualTo("READY");
    load.set(new Throttle.Load(0, 0.9));
    assertThat(w.runOnce("w")).isFalse();

    load.set(new Throttle.Load(0.1, 0.1));
    assertThat(w.runOnce("w")).isTrue();
    assertThat(db.state(id)).isEqualTo("SUCCEEDED");
  }

  @Test
  void invalidClaimArgumentsPropagate() {
    TaskWorkers w = workers();
    assertThatThrownBy(() -> w.runOnce(" ")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void heartbeatKeepsTheLeaseAndStopsWithTheTask() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Fake a = new Fake("A");
    a.action = l -> {
      engine.start(l);
      started.countDown();
      block(release);
      engine.beginValidation(l);
      engine.complete(l, "{}");
    };
    long id = task("a", "A");
    TaskWorkers w = workers(a);

    try (LogCapture logs = new LogCapture()) {
      Future<Boolean> run = bg.submit(() -> w.runOnce("w"));
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      Thread.sleep(LEASE.toMillis() + 400); // longer than one lease: only heartbeats keep it
      assertThat(engine.recoverExpiredLeases()).isZero();
      assertThat(db.state(id)).isEqualTo("RUNNING");
      release.countDown();
      assertThat(run.get(5, TimeUnit.SECONDS)).isTrue();
      Thread.sleep(LEASE.toMillis()); // a heartbeat still running on the finished task would log a failure
      assertThat(logs.text()).doesNotContain("heartbeat");
    }
    assertThat(db.state(id)).isEqualTo("SUCCEEDED");
    assertThat(threads("smg-heartbeat")).isNotEmpty();
    assertThat(Thread.getAllStackTraces().keySet()).filteredOn(t -> t.getName().equals("smg-heartbeat"))
        .allMatch(Thread::isDaemon);
  }

  @Test
  void lostLeaseInterruptsTheHandlerAndNothingIsSettled() throws Exception {
    AtomicReference<Boolean> interrupted = new AtomicReference<>(false);
    Fake a = new Fake("A");
    a.action = l -> {
      engine.fail(l, "own failure", false); // the lease is released, so the next heartbeat is rejected
      try {
        Thread.sleep(LEASE.toMillis() * 10);
      } catch (InterruptedException e) {
        interrupted.set(true);
        throw new IllegalStateException("interrupted");
      }
    };
    long id = task("a", "A");
    try (LogCapture logs = new LogCapture()) {
      assertThat(workers(a).runOnce("w")).isTrue();
      assertThat(logs.text()).contains("WARN lease of task " + id + " lost; interrupting its handler")
          .doesNotContain("already settled");
    }
    assertThat(interrupted.get()).isTrue();
    assertThat(db.state(id)).isEqualTo("FAILED_TERMINAL");
    assertThat(lastError(id)).isEqualTo("own failure");
    assertThat(Thread.currentThread().isInterrupted()).isFalse();
  }

  @Test
  void theInterruptIsClearedWhenTheHandlerReturnsWithoutNoticingIt() throws Exception {
    Fake a = new Fake("A");
    a.action = l -> {
      engine.fail(l, "own failure", false); // the next heartbeat finds the lease gone
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (!Thread.currentThread().isInterrupted() && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
    };
    task("a", "A");
    assertThat(workers(a).runOnce("w")).isTrue();
    assertThat(Thread.currentThread().isInterrupted()).isFalse();
  }

  @Test
  void aHeartbeatFailureOtherThanALostLeaseIsLoggedAndDoesNotKillTheTask() throws Exception {
    TaskEngine flaky = new TaskEngine(db.ds, new DataSourceTransactionManager(db.ds), TestDb.PROPS, Clock.systemUTC()) {
      @Override
      public void heartbeat(Lease lease) {
        throw new IllegalStateException("db down");
      }
    };
    Fake a = new Fake("A");
    a.action = l -> {
      try {
        Thread.sleep(LEASE.toMillis() / 2 + 50); // past one heartbeat, inside the lease
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
      a.complete(l);
    };
    long id = task("a", "A");
    try (LogCapture logs = new LogCapture()) {
      assertThat(new TaskWorkers(flaky, List.of(a), throttle, PROPS, "test-node").runOnce("w")).isTrue();
      assertThat(logs.text()).contains("WARN heartbeat for task " + id + " failed | " + IllegalStateException.class.getName());
    }
    assertThat(db.state(id)).isEqualTo("SUCCEEDED");
  }

  @Test
  void aLateLeaseLossNeverInterruptsAFinishedAttempt() {
    TaskWorkers.Attempt attempt = new TaskWorkers.Attempt(Thread.currentThread());
    attempt.finish();
    attempt.leaseLost();
    assertThat(attempt.lost()).isTrue();
    assertThat(Thread.currentThread().isInterrupted()).isFalse();
  }

  @Test
  void workersDrainTheQueueOnNamedThreadsAndStartIsIdempotent() throws Exception {
    Set<String> threadNames = ConcurrentHashMap.newKeySet();
    Set<String> workerIds = ConcurrentHashMap.newKeySet();
    Fake a = new Fake("A");
    a.action = l -> {
      threadNames.add(Thread.currentThread().getName());
      workerIds.add(l.workerId());
      a.complete(l);
    };
    for (int i = 0; i < 20; i++) {
      task("a" + i, "A");
    }
    TaskWorkers w = workers(a);
    assertThat(w.isRunning()).isFalse();

    w.start();
    w.start();

    assertThat(w.isRunning()).isTrue();
    await(() -> a.seen.size() == 20);
    await(() -> threads(WORKER_THREADS).equals(Set.of("smg-worker-test-node-1", "smg-worker-test-node-2")));
    assertThat(threadNames).isSubsetOf("smg-worker-test-node-1", "smg-worker-test-node-2");
    assertThat(workerIds).isSubsetOf("test-node-w1", "test-node-w2");
    w.stop();
    assertThat(w.isRunning()).isFalse();
    w.stop();
    await(() -> threads(WORKER_THREADS).isEmpty());
  }

  @Test
  void workersSurviveAClaimErrorAndBackOff() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    TaskEngine flaky = new TaskEngine(db.ds, new DataSourceTransactionManager(db.ds), TestDb.PROPS, Clock.systemUTC()) {
      @Override
      public Optional<Lease> claimNext(String workerId, Duration leaseDuration) {
        if (calls.getAndIncrement() == 0) {
          throw new IllegalStateException("db down");
        }
        return super.claimNext(workerId, leaseDuration);
      }
    };
    Fake a = new Fake("A");
    long id = task("a", "A");
    workers = new TaskWorkers(flaky, List.of(a), throttle, props(1, Duration.ofSeconds(5)), "test-node");
    try (LogCapture logs = new LogCapture()) {
      workers.start();
      await(() -> db.state(id).equals("SUCCEEDED"));
      assertThat(logs.text()).contains("ERROR worker test-node-w1 failed to claim; backing off | "
          + "java.lang.IllegalStateException: db down");
    }
  }

  @Test
  void throttledWorkersClaimNothingUntilLoadRecovers() throws Exception {
    Fake a = new Fake("A");
    long id = task("a", "A");
    load.set(new Throttle.Load(0.95, 0.95));
    workers(a).start();

    Thread.sleep(300);
    assertThat(db.state(id)).isEqualTo("READY");
    load.set(new Throttle.Load(0.1, 0.1));
    await(() -> db.state(id).equals("SUCCEEDED"));
  }

  @Test
  void shutdownStopsClaimingAndLetsTheInFlightTaskFinish() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Fake a = new Fake("A");
    a.action = l -> {
      started.countDown();
      block(release);
      a.complete(l);
    };
    long first = task("a", "A");
    workers = new TaskWorkers(engine, List.of(a), throttle, props(1, Duration.ofSeconds(20)), "test-node");
    workers.start();
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    long second = task("b", "A");

    Future<?> stopping = bg.submit((Runnable) workers::stop);
    Thread.sleep(300);
    assertThat(stopping.isDone()).as("stop waits for the in-flight task").isFalse();
    assertThat(workers.isRunning()).isTrue();
    release.countDown();
    stopping.get(5, TimeUnit.SECONDS);

    assertThat(db.state(first)).isEqualTo("SUCCEEDED");
    Thread.sleep(150);
    assertThat(db.state(second)).as("nothing claimed after stop").isEqualTo("READY");
    assertThat(workers.isRunning()).isFalse();
  }

  @Test
  void shutdownTimeoutInterruptsTheTaskAndLeavesItRetryable() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    Fake a = new Fake("A");
    a.action = l -> {
      engine.start(l);
      started.countDown();
      try {
        new CountDownLatch(1).await();
      } catch (InterruptedException e) {
        throw new IllegalStateException("interrupted", e);
      }
    };
    long id = task("a", "A");
    workers = new TaskWorkers(engine, List.of(a), throttle, props(1, Duration.ofMillis(200)), "test-node");
    workers.start();
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

    long t0 = System.nanoTime();
    workers.stop();

    assertThat(Duration.ofNanos(System.nanoTime() - t0)).isBetween(Duration.ofMillis(150), Duration.ofSeconds(10));
    await(() -> db.state(id).equals("RETRY_WAIT"));
    await(() -> threads(WORKER_THREADS).isEmpty());
  }

  @Test
  void interruptedStopStillShutsTheWorkersDown() throws Exception {
    // A busy worker keeps the pool alive, so awaitTermination really waits and sees the caller's interrupt.
    CountDownLatch started = new CountDownLatch(1);
    Fake a = new Fake("A");
    a.action = l -> {
      engine.start(l);
      started.countDown();
      try {
        new CountDownLatch(1).await();
      } catch (InterruptedException e) {
        throw new IllegalStateException("interrupted", e);
      }
    };
    long id = task("a", "A");
    workers = new TaskWorkers(engine, List.of(a), throttle, props(1, Duration.ofSeconds(30)), "test-node");
    workers.start();
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    long t0 = System.nanoTime();
    Thread.currentThread().interrupt();
    workers.stop();
    assertThat(Thread.interrupted()).as("interrupt status is preserved").isTrue();
    assertThat(workers.isRunning()).isFalse();
    assertThat(Duration.ofNanos(System.nanoTime() - t0)).as("no wait for the 30 s timeout")
        .isLessThan(Duration.ofSeconds(10));
    await(() -> db.state(id).equals("RETRY_WAIT"));
  }

  @Test
  void interruptedIdleWorkersLeaveTheirLoop() throws Exception {
    workers(new Fake("A")).start();
    await(() -> threads(WORKER_THREADS).size() == 2);
    Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith(WORKER_THREADS))
        .forEach(Thread::interrupt);
    Thread.sleep(200);
    long id = task("a", "A");
    Thread.sleep(300);
    assertThat(db.state(id)).as("no worker loop is left to claim").isEqualTo("READY");
    assertThat(workers.isRunning()).isTrue();
  }

  @Test
  void restartAfterStopWorks() throws Exception {
    Fake a = new Fake("A");
    long first = task("a", "A");
    TaskWorkers w = workers(a);
    w.start();
    await(() -> db.state(first).equals("SUCCEEDED"));
    w.stop();
    long second = task("b", "A");
    w.start();
    await(() -> db.state(second).equals("SUCCEEDED"));
    assertThat(w.isRunning()).isTrue();
  }
}
