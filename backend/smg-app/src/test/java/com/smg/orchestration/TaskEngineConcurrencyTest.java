package com.smg.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Eight workers drain a fan-in DAG concurrently: no task is claimed twice, none is lost, and the sink runs last.
 * H2 locks rows differently from Oracle (see data-model.md); with SMG_ORACLE_URL set this runs against Oracle.
 */
class TaskEngineConcurrencyTest {
  static final int WORKERS = 8;
  static final int LEAVES = 400;

  @Test
  void eightWorkersNeverClaimTheSameTaskAndLoseNone() throws Exception {
    try (TestDb db = new TestDb()) {
      db.clock.now = java.time.Instant.now();
      TaskEngine engine = db.engine();
      Set<Long> leaves = new HashSet<>();
      for (int i = 0; i < LEAVES; i++) {
        leaves.add(engine.create("leaf-" + i, "EXTRACT", 0, Set.of()));
      }
      long sink = engine.create("sink", "AGGREGATE", 0, leaves);

      Set<Long> claimed = ConcurrentHashMap.newKeySet();
      AtomicInteger duplicates = new AtomicInteger();
      AtomicInteger succeeded = new AtomicInteger();
      List<Long> order = java.util.Collections.synchronizedList(new ArrayList<>());
      ExecutorService pool = Executors.newFixedThreadPool(WORKERS);
      List<Future<?>> futures = new ArrayList<>();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      for (int w = 0; w < WORKERS; w++) {
        String worker = "w" + w;
        futures.add(pool.submit(() -> {
          while (succeeded.get() < LEAVES + 1 && System.nanoTime() < deadline) {
            engine.claimNext(worker, Duration.ofMinutes(5)).ifPresentOrElse(lease -> {
              if (!claimed.add(lease.taskId())) {
                duplicates.incrementAndGet();
              }
              order.add(lease.taskId());
              engine.start(lease);
              engine.beginValidation(lease);
              engine.complete(lease, "{}");
              succeeded.incrementAndGet();
            }, Thread::yield);
          }
        }));
      }
      for (Future<?> f : futures) {
        f.get(90, TimeUnit.SECONDS);
      }
      pool.shutdown();

      assertThat(duplicates).hasValue(0);
      assertThat(claimed).hasSize(LEAVES + 1);
      assertThat(order.get(order.size() - 1)).isEqualTo(sink);
      assertThat(db.jdbc.sql("SELECT COUNT(*) FROM analysis_task WHERE state = 'SUCCEEDED' AND attempt_count = 1")
          .query(Integer.class).single()).isEqualTo(LEAVES + 1);
    }
  }
}
