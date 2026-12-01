package com.smg.ai;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Per-instance breaker (DRD §7.3; shared state not required). Only retryable failures count. After the open period
 * the next calls are trials (HALF_OPEN, at most two in flight because of the slot limit): success closes, failure reopens.
 */
final class CircuitBreaker {
  enum State { CLOSED, OPEN, HALF_OPEN }

  private final int threshold;
  private final Duration openFor;
  private final Clock clock;
  private State state = State.CLOSED;
  private int failures;
  private Instant openedAt;

  CircuitBreaker(int threshold, Duration openFor, Clock clock) {
    this.threshold = threshold;
    this.openFor = openFor;
    this.clock = clock;
  }

  /** Throws {@link PrimaryUnavailable} while OPEN; moves to HALF_OPEN once the open period has passed. */
  synchronized void check() {
    if (state == State.OPEN) {
      if (clock.instant().isBefore(openedAt.plus(openFor))) {
        throw new PrimaryUnavailable();
      }
      state = State.HALF_OPEN;
    }
  }

  synchronized void success() {
    state = State.CLOSED;
    failures = 0;
  }

  synchronized void failure() {
    if (state == State.HALF_OPEN || ++failures >= threshold) {
      state = State.OPEN;
      openedAt = clock.instant();
    }
  }

  /** True while calls would still fail fast (OPEN and the open period has not passed). */
  synchronized boolean isOpen() {
    return state == State.OPEN && clock.instant().isBefore(openedAt.plus(openFor));
  }

  synchronized State state() {
    return state;
  }
}
