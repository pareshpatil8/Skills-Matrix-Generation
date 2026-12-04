package com.smg.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

class SlotLeasesTest {
  final AiDb db = new AiDb();
  final List<Duration> sleeps = new ArrayList<>();
  final Sleeper countingSleeper = d -> {
    sleeps.add(d);
    Sleeper.REAL.sleep(d);
  };

  @AfterEach
  void close() {
    db.close();
  }

  SlotLeases slots(Duration lease, Duration wait) {
    return new SlotLeases(db.ds, db.tx, Clock.systemUTC(), lease, wait, countingSleeper, 2);
  }

  String holder(int slot) {
    return db.jdbc.sql("SELECT holder FROM api_slot_lease WHERE slot_no = ?").param(slot).query(String.class).optional()
        .orElse(null);
  }

  OffsetDateTime leaseUntil(int slot) {
    return db.jdbc.sql("SELECT lease_until FROM api_slot_lease WHERE slot_no = ?").param(slot)
        .query(OffsetDateTime.class).single();
  }

  @Test
  void exactlyTwoSlotsAreHandedOutAndReleased() {
    SlotLeases slots = slots(Duration.ofMinutes(1), Duration.ZERO);
    SlotLeases.Slot a = slots.acquire();
    SlotLeases.Slot b = slots.acquire();
    assertThat(List.of(a.number, b.number)).containsExactly(1, 2);
    assertThat(holder(1)).isNotNull();
    assertThat(slots.inUse()).isEqualTo(2);
    assertThatThrownBy(slots::acquire).isInstanceOfSatisfying(QwenException.class,
        e -> assertThat(e.kind()).isEqualTo(QwenException.Kind.NO_SLOT));
    assertThat(sleeps).isEmpty();
    a.close();
    assertThat(holder(1)).isNull();
    assertThat(slots.inUse()).isEqualTo(1);
    try (SlotLeases.Slot c = slots.acquire()) {
      assertThat(c.number).isEqualTo(1);
    }
    b.close();
    assertThat(slots.inUse()).isZero();
  }

  @Test
  void waitsByPollingUntilSlotWaitRunsOut() {
    db.holdAll("CURRENT_TIMESTAMP + INTERVAL '1' HOUR");
    assertThatThrownBy(slots(Duration.ofMinutes(1), Duration.ofMillis(120))::acquire)
        .isInstanceOf(QwenException.class);
    assertThat(sleeps).isNotEmpty().allMatch(SlotLeases.POLL::equals);
  }

  @Test
  void waiterGetsTheSlotOnceItIsFreed() throws Exception {
    SlotLeases slots = slots(Duration.ofMinutes(1), Duration.ofSeconds(10));
    SlotLeases.Slot a = slots.acquire();
    SlotLeases.Slot b = slots.acquire();
    CompletableFuture<SlotLeases.Slot> waiter = CompletableFuture.supplyAsync(slots::acquire);
    Sleeper.REAL.sleep(Duration.ofMillis(200));
    assertThat(waiter).isNotDone();
    b.close();
    try (SlotLeases.Slot c = waiter.get()) {
      assertThat(c.number).isEqualTo(2);
    }
    a.close();
  }

  @Test
  void expiredLeaseIsReclaimedAndNotCountedInUse() {
    db.holdAll("CURRENT_TIMESTAMP - INTERVAL '1' SECOND");
    SlotLeases slots = slots(Duration.ofMinutes(1), Duration.ZERO);
    assertThat(slots.inUse()).isZero();
    try (SlotLeases.Slot s = slots.acquire()) {
      assertThat(holder(s.number)).isNotEqualTo("other");
      assertThat(slots.inUse()).isEqualTo(1);
    }
  }

  @Test
  void closeLeavesASlotAnotherHolderReclaimed() {
    SlotLeases.Slot s = slots(Duration.ofMinutes(1), Duration.ZERO).acquire();
    db.jdbc.sql("UPDATE api_slot_lease SET holder = 'other' WHERE slot_no = ?").param(s.number).update();
    s.close();
    assertThat(holder(s.number)).isEqualTo("other");
  }

  @Test
  void heartbeatRenewsTheLeaseUntilClosed() {
    SlotLeases.Slot s = slots(Duration.ofSeconds(1), Duration.ZERO).acquire();
    OffsetDateTime first = leaseUntil(s.number);
    Sleeper.REAL.sleep(Duration.ofMillis(700));
    assertThat(leaseUntil(s.number)).isAfter(first);
    s.close();
  }

  @Test
  void heartbeatFailureIsLoggedWithoutDetails() {
    SlotLeases.Slot s = slots(Duration.ofSeconds(1), Duration.ZERO).acquire();
    try (LogCapture logs = new LogCapture()) {
      db.ds.close();
      Sleeper.REAL.sleep(Duration.ofMillis(700));
      assertThat(logs.text()).contains("WARN Qwen slot " + s.number + " heartbeat failed: ");
    }
    assertThatThrownBy(s::close).isInstanceOf(DataAccessException.class);
  }

  /** A claimant whose candidate query always returns slot 1, as if its SELECT ran before another claim committed. */
  SlotLeases staleSlots() {
    return new SlotLeases(db.ds, db.tx, Clock.systemUTC(), Duration.ofMinutes(1), Duration.ZERO, countingSleeper, 2) {
      @Override
      Integer candidate(OffsetDateTime now) {
        return 1;
      }
    };
  }

  @Test
  void twoClaimantsSeeingTheSameCandidateYieldExactlyOneWinner() {
    SlotLeases.Slot winner = staleSlots().acquire();
    assertThat(winner.number).isEqualTo(1);
    String holder = holder(1);
    assertThatThrownBy(staleSlots()::acquire).isInstanceOfSatisfying(QwenException.class,
        e -> assertThat(e.kind()).isEqualTo(QwenException.Kind.NO_SLOT));
    assertThat(holder(1)).isEqualTo(holder);
    assertThat(holder(2)).isNull();
    winner.close();
  }

  @Test
  void aStaleCandidateBeyondMaxConnectionsIsNotClaimed() {
    SlotLeases slots = new SlotLeases(db.ds, db.tx, Clock.systemUTC(), Duration.ofMinutes(1), Duration.ZERO,
        countingSleeper, 1) {
      @Override
      Integer candidate(OffsetDateTime now) {
        return 2;
      }
    };
    assertThatThrownBy(slots::acquire).isInstanceOf(QwenException.class);
    assertThat(holder(2)).isNull();
  }

  @Test
  void maxConnectionsOneHandsOutOnlySlotOne() {
    SlotLeases slots = new SlotLeases(db.ds, db.tx, Clock.systemUTC(), Duration.ofMinutes(1), Duration.ZERO,
        countingSleeper, 1);
    try (SlotLeases.Slot s = slots.acquire()) {
      assertThat(s.number).isEqualTo(1);
      assertThatThrownBy(slots::acquire).isInstanceOf(QwenException.class);
    }
  }

  @Test
  void startupFailsWhenTheSlotRowsDoNotMatchMaxConnections() {
    assertThatThrownBy(() -> new SlotLeases(db.ds, db.tx, Clock.systemUTC(), Duration.ofMinutes(1), Duration.ZERO,
        countingSleeper, 3)).isInstanceOf(IllegalStateException.class)
        .hasMessage("smg.ai.qwen.max-connections=3 but api_slot_lease has 2 slot rows up to 3");
  }

  @Test
  void aCooledDownSlotStaysTakenUntilTheCoolDownEnds() {
    TestClock clock = new TestClock();
    SlotLeases slots = new SlotLeases(db.ds, db.tx, clock, Duration.ofMinutes(1), Duration.ZERO, countingSleeper, 1);
    SlotLeases.Slot s = slots.acquire();
    s.coolDown(Duration.ofMinutes(5));
    s.close();
    assertThat(holder(1)).isEqualTo("transport-cooldown");
    assertThat(leaseUntil(1).toInstant()).isEqualTo(clock.now.plus(Duration.ofMinutes(5)));
    clock.advance(Duration.ofMinutes(5));
    assertThat(slots.inUse()).isEqualTo(1);
    assertThatThrownBy(slots::acquire).isInstanceOf(QwenException.class);
    clock.advance(Duration.ofMillis(1));
    try (SlotLeases.Slot again = slots.acquire()) {
      assertThat(again.number).isEqualTo(1);
    }
    assertThat(holder(1)).isNull();
  }
}
