package com.smg.ai;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Global Qwen concurrency (PR-F018, DRD §27.2): api_slot_lease rows 1..max-connections are the only permits, so the
 * limit holds across JVMs. A held slot is renewed by a heartbeat every lease/3; a crashed holder's slot is free once
 * lease_until passes. After transport loss the server may still count the connection, so the slot stays taken for a
 * cool-down instead of being freed (T51).
 */
class SlotLeases {
  static final Duration POLL = Duration.ofMillis(50);
  private static final Logger log = LoggerFactory.getLogger(SlotLeases.class);
  // No FETCH FIRST with SKIP LOCKED (ORA-02014): the cursor is capped at one row instead; Oracle locks as it fetches.
  private static final String CLAIM_SQL = "SELECT slot_no FROM api_slot_lease WHERE (holder IS NULL OR lease_until < ?) "
      + "AND slot_no <= ? ORDER BY slot_no FOR UPDATE SKIP LOCKED";
  private static final ScheduledExecutorService HEARTBEATS =
      Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("qwen-slot-heartbeat").factory());

  /** A held slot; {@link #close} stops the heartbeat and frees the row (only if this holder still owns it). */
  final class Slot implements AutoCloseable {
    final int number;
    private final String holder;
    private final ScheduledFuture<?> heartbeat;
    private Duration coolDown;

    private Slot(int number, String holder, ScheduledFuture<?> heartbeat) {
      this.number = number;
      this.holder = holder;
      this.heartbeat = heartbeat;
    }

    /** {@link #close} then keeps the row taken for {@code d} under a holder no heartbeat renews. */
    void coolDown(Duration d) {
      coolDown = d;
    }

    @Override
    public void close() {
      heartbeat.cancel(false);
      if (coolDown == null) {
        jdbc.sql("UPDATE api_slot_lease SET holder = NULL, lease_until = NULL WHERE slot_no = ? AND holder = ?")
            .params(number, holder).update();
      } else {
        jdbc.sql("UPDATE api_slot_lease SET holder = 'transport-cooldown', lease_until = ? WHERE slot_no = ? "
            + "AND holder = ?").params(now().plus(coolDown), number, holder).update();
      }
    }
  }

  private final JdbcClient jdbc;
  private final JdbcTemplate claimQuery;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final Duration lease;
  private final Duration wait;
  private final Sleeper sleeper;
  private final int max;

  /** Fails when fewer than {@code max} slot rows exist: the table must match smg.ai.qwen.max-connections. */
  SlotLeases(DataSource ds, PlatformTransactionManager txManager, Clock clock, Duration lease, Duration wait,
      Sleeper sleeper, int max) {
    this.jdbc = JdbcClient.create(ds);
    this.claimQuery = new JdbcTemplate(ds);
    this.claimQuery.setMaxRows(1);
    this.tx = new TransactionTemplate(txManager);
    this.clock = clock;
    this.lease = lease;
    this.wait = wait;
    this.sleeper = sleeper;
    this.max = max;
    int rows = jdbc.sql("SELECT COUNT(*) FROM api_slot_lease WHERE slot_no <= ?").param(max).query(Integer.class)
        .single();
    if (rows != max) {
      throw new IllegalStateException("smg.ai.qwen.max-connections=" + max + " but api_slot_lease has " + rows
          + " slot rows up to " + max);
    }
  }

  /** Waits up to slot-wait for a free (or expired) slot, polling; then fails with retryable NO_SLOT. */
  Slot acquire() {
    Instant deadline = clock.instant().plus(wait);
    String holder = UUID.randomUUID().toString();
    while (true) {
      Integer slot = tx.execute(s -> claim(holder));
      if (slot != null) {
        long period = lease.toMillis() / 3;
        return new Slot(slot, holder,
            HEARTBEATS.scheduleAtFixedRate(() -> renew(slot, holder), period, period, TimeUnit.MILLISECONDS));
      }
      if (!clock.instant().isBefore(deadline)) {
        throw new QwenException(QwenException.Kind.NO_SLOT, 0);
      }
      sleeper.sleep(POLL);
    }
  }

  int inUse() {
    return jdbc.sql("SELECT COUNT(*) FROM api_slot_lease WHERE holder IS NOT NULL AND lease_until >= ?")
        .param(now()).query(Integer.class).single();
  }

  private Integer claim(String holder) {
    OffsetDateTime now = now();
    Integer slot = candidate(now);
    // The UPDATE repeats the free predicate and bound and is the arbiter; 0 rows = lost the race, acquire() polls again.
    boolean won = slot != null && jdbc.sql("UPDATE api_slot_lease SET holder = ?, lease_until = ? WHERE slot_no = ? "
        + "AND slot_no <= ? AND (holder IS NULL OR lease_until < ?)")
        .params(holder, now.plus(lease), slot, max, now).update() == 1;
    return won ? slot : null;
  }

  /** Next free slot number, or null; a test seam (the result may be stale, so the claim UPDATE re-checks it). */
  Integer candidate(OffsetDateTime now) {
    return DataAccessUtils.singleResult(claimQuery.queryForList(CLAIM_SQL, Integer.class, now, max));
  }

  private void renew(int slot, String holder) {
    try {
      jdbc.sql("UPDATE api_slot_lease SET lease_until = ? WHERE slot_no = ? AND holder = ?")
          .params(now().plus(lease), slot, holder).update();
    } catch (RuntimeException e) { // keep the heartbeat alive; the next tick retries before the lease runs out
      log.warn("Qwen slot {} heartbeat failed: {}", slot, e.getClass().getSimpleName());
    }
  }

  private OffsetDateTime now() {
    return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }
}
