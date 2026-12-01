package com.smg.orchestration;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Scheduled delta collection (PR-F012, N013). {@code smg.scheduler.delta-cron} has no default, so nothing runs
 * unless configured (Spring's "-" disables the trigger). Of several pods in the execution domain only the holder of
 * the {@code scheduler_lock} lease submits. A missed tick is never replayed: the next tick reads from the stored
 * cursors, so nothing is lost.
 */
@Component
public class DeltaScheduler {
  static final String LOCK = "delta-collection";

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final RefreshService refresh;
  private final String holder;
  private final Duration lease;
  private final Clock clock;

  @Autowired
  DeltaScheduler(DataSource dataSource, PlatformTransactionManager txManager, RefreshService refresh,
      @Value("${smg.scheduler.lock-lease:PT15M}") Duration lease) {
    this(dataSource, txManager, refresh, OrchestrationConfig.NODE_ID, lease, Clock.systemUTC());
  }

  DeltaScheduler(DataSource dataSource, PlatformTransactionManager txManager, RefreshService refresh, String holder,
      Duration lease, Clock clock) {
    if (!lease.isPositive()) {
      throw new IllegalArgumentException("smg.scheduler.lock-lease must be positive");
    }
    this.jdbc = JdbcClient.create(dataSource);
    this.tx = new TransactionTemplate(txManager);
    this.refresh = refresh;
    this.holder = holder;
    this.lease = lease;
    this.clock = clock;
  }

  /** Returns how many tasks were submitted; 0 when another pod holds the lock. */
  @Scheduled(cron = "${smg.scheduler.delta-cron:-}")
  public int tick() {
    if (!acquire()) {
      return 0;
    }
    // Scheduled runs use negative ids so they never collide with assessment runs.
    return refresh.refresh(-clock.instant().getEpochSecond(), null, Set.of(), "scheduler").size();
  }

  /** Takes or renews the lease: allowed if free, expired or already ours. */
  boolean acquire() {
    OffsetDateTime now = OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
    int renewed = tx.execute(s -> jdbc.sql("UPDATE scheduler_lock SET holder = ?, locked_at = ?, lease_until = ? "
            + "WHERE lock_name = ? AND (holder = ? OR lease_until <= ?)")
        .params(holder, now, now.plus(lease), LOCK, holder, now).update());
    if (renewed == 1) {
      return true;
    }
    // Own transaction: a lost insert race must not poison anything else. A live lease of another holder also
    // lands here (the row exists), which is the same "not ours" answer.
    try {
      tx.executeWithoutResult(s -> jdbc.sql("INSERT INTO scheduler_lock (lock_name, holder, locked_at, lease_until) "
          + "VALUES (?, ?, ?, ?)").params(LOCK, holder, now, now.plus(lease)).update());
      return true;
    } catch (DuplicateKeyException other) {
      return false;
    }
  }
}
