package com.smg.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** PR-F012, N013: one scheduler owns the lock; a missed tick is not replayed. */
class DeltaSchedulerTest {
  static final Duration LEASE = Duration.ofMinutes(15);

  final TestDb db = new TestDb();
  final RefreshService refresh = mock(RefreshService.class);

  @AfterEach
  void close() {
    db.close();
  }

  DeltaScheduler scheduler(String holder) {
    return new DeltaScheduler(db.ds, new DataSourceTransactionManager(db.ds), refresh, holder, LEASE, db.clock);
  }

  String holder() {
    return db.jdbc.sql("SELECT holder FROM scheduler_lock WHERE lock_name = ?").param(DeltaScheduler.LOCK)
        .query(String.class).single();
  }

  OffsetDateTime leaseUntil() {
    return db.jdbc.sql("SELECT lease_until FROM scheduler_lock WHERE lock_name = ?").param(DeltaScheduler.LOCK)
        .query(OffsetDateTime.class).single();
  }

  @Test
  void onlyOneOfTwoSchedulersSubmitsAndTheHolderRenews() {
    when(refresh.refresh(anyLong(), isNull(), eq(Set.of()), eq("scheduler"))).thenReturn(List.of(7L, 8L));
    DeltaScheduler a = scheduler("A");
    DeltaScheduler b = scheduler("B");
    long run = -db.clock.instant().getEpochSecond();

    assertThat(a.tick()).isEqualTo(2);
    assertThat(b.tick()).isZero();
    verify(refresh, times(1)).refresh(run, null, Set.of(), "scheduler");
    assertThat(holder()).isEqualTo("A");
    assertThat(leaseUntil().toInstant()).isEqualTo(db.clock.instant().plus(LEASE));

    db.clock.advance(Duration.ofMinutes(5));
    assertThat(a.tick()).isEqualTo(2);
    assertThat(b.tick()).isZero();
    assertThat(holder()).isEqualTo("A");
    assertThat(leaseUntil().toInstant()).isEqualTo(db.clock.instant().plus(LEASE));
  }

  @Test
  void anotherSchedulerTakesOverExactlyWhenTheLeaseExpires() {
    DeltaScheduler a = scheduler("A");
    DeltaScheduler b = scheduler("B");
    assertThat(a.acquire()).isTrue();

    db.clock.advance(LEASE.minusNanos(1_000));
    assertThat(b.acquire()).isFalse();
    db.clock.advance(Duration.ofNanos(1_000));
    assertThat(b.acquire()).isTrue();
    assertThat(holder()).isEqualTo("B");
    assertThat(a.acquire()).isFalse();
  }

  @Test
  void missedTicksAreNotReplayed() {
    when(refresh.refresh(anyLong(), isNull(), eq(Set.of()), eq("scheduler"))).thenReturn(List.of(1L));
    DeltaScheduler a = scheduler("A");
    Instant day1 = db.clock.instant();
    a.tick();

    db.clock.advance(Duration.ofDays(3)); // the node was down for three cron firings
    verify(refresh, times(1)).refresh(anyLong(), isNull(), eq(Set.of()), eq("scheduler"));
    a.tick();

    verify(refresh, times(2)).refresh(anyLong(), isNull(), eq(Set.of()), eq("scheduler"));
    verify(refresh).refresh(-day1.getEpochSecond(), null, Set.of(), "scheduler");
    verify(refresh).refresh(-day1.plus(Duration.ofDays(3)).getEpochSecond(), null, Set.of(), "scheduler");
  }

  @Test
  void concurrentSchedulersNeverBothAcquire() throws Exception {
    int n = 8;
    ExecutorService pool = Executors.newFixedThreadPool(n);
    try {
      for (int round = 0; round < 5; round++) {
        db.jdbc.sql("DELETE FROM scheduler_lock").update();
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < n; i++) {
          DeltaScheduler s = scheduler("S" + i);
          results.add(pool.submit(() -> {
            go.await();
            return s.acquire();
          }));
        }
        go.countDown();
        int winners = 0;
        for (Future<Boolean> f : results) {
          winners += f.get(30, TimeUnit.SECONDS) ? 1 : 0;
        }
        assertThat(winners).as("round " + round).isEqualTo(1);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void leaseMustBePositive() {
    assertThatThrownBy(() -> new DeltaScheduler(db.ds, new DataSourceTransactionManager(db.ds), refresh, "A",
        Duration.ZERO, db.clock)).isInstanceOf(IllegalArgumentException.class);
    assertThat(new DeltaScheduler(db.ds, new DataSourceTransactionManager(db.ds), refresh, "A", Duration.ofMillis(1),
        db.clock).acquire()).isTrue();
  }
}
