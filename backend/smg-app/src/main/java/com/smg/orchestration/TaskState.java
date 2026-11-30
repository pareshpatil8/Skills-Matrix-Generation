package com.smg.orchestration;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/** DRD §7.3 reliability states. Fallback, quarantine and cancel transitions belong to T17/T19/T13. */
public enum TaskState {
  PENDING, READY, LEASED, RUNNING, VALIDATING, SUCCEEDED,
  RETRY_WAIT, FALLBACK_ELIGIBLE, FALLBACK_RUNNING, QUARANTINED, FAILED_TERMINAL, CANCELED;

  // PENDING->READY (dependencies done), READY/RETRY_WAIT->LEASED (claim), active->READY (lease recovery) run as SQL.
  private static final Map<TaskState, Set<TaskState>> NEXT = Map.of(
      PENDING, EnumSet.of(READY),
      READY, EnumSet.of(LEASED),
      RETRY_WAIT, EnumSet.of(LEASED),
      LEASED, EnumSet.of(RUNNING, READY, RETRY_WAIT, FAILED_TERMINAL),
      RUNNING, EnumSet.of(VALIDATING, READY, RETRY_WAIT, FAILED_TERMINAL),
      VALIDATING, EnumSet.of(SUCCEEDED, READY, RETRY_WAIT, FAILED_TERMINAL));

  boolean canMoveTo(TaskState to) {
    return NEXT.getOrDefault(this, Set.of()).contains(to);
  }
}
