package com.smg.ai;

import com.smg.ai.FallbackProperties.Authority;
import com.smg.ai.QwenService.ChatResult;
import com.smg.ai.QwenService.Message;
import com.smg.ai.TriageResult.Source;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Outage routing (AT-07, PR-F019, PR-F020). The primary is unavailable when its breaker is open or its retries are
 * exhausted. Then triage goes to the fallback; semantic work goes to the fallback only under SEMANTIC_QUALIFIED,
 * otherwise it waits (RETRY_WAIT with a reason, durable checkpoint, no score). An empty Optional means the task was
 * deferred: the handler must stop. Slot contention (NO_SLOT) only waits, it never reaches the fallback. Other primary failures (rejected, truncated, TLS) are not outages and propagate.
 */
public class FallbackRouter {
  public static final String RECHECK_TYPE = "TRIAGE_RECHECK";

  private final QwenService primary;
  private final FallbackService fallback;
  private final TaskEngine engine;
  private final FallbackRecheck rechecks;
  private final FallbackProperties props;
  private final Clock clock;

  FallbackRouter(QwenService primary, FallbackService fallback, TaskEngine engine, FallbackRecheck rechecks,
      FallbackProperties props, Clock clock) {
    this.primary = primary;
    this.fallback = fallback;
    this.engine = engine;
    this.rechecks = rechecks;
    this.props = props;
    this.clock = clock;
  }

  /** Triage on the primary; on outage on the fallback. Empty when both are unavailable (task deferred). */
  public Optional<TriageResult> triage(Lease lease, long primaryConfigId, long fallbackConfigId, String item) {
    try {
      ChatResult r = primary.chat(lease.taskId(), primaryConfigId, Triage.prompt(item));
      return Optional.of(new TriageResult(Triage.parse(r.content()), Source.PRIMARY));
    } catch (PrimaryUnavailable | QwenException e) {
      String down = waitReason(e);
      if (busy(e)) { // contention is not an outage: wait for a slot, never ask the fallback
        engine.defer(lease, down, backoff(lease));
        return Optional.empty();
      }
      try {
        return Optional.of(fallback.triage(lease.taskId(), fallbackConfigId, item));
      } catch (QwenException f) {
        engine.defer(lease, down + "; fallback failed: " + f.kind(), backoff(lease));
        return Optional.empty();
      }
    }
  }

  /**
   * Re-runs the triage of a flagged fallback verdict on the primary only and records the answer on fallback_recheck.
   * Empty when the primary is down or busy: the re-check task waits (never fails). Other failures propagate.
   */
  public Optional<TriageVerdict> recheck(Lease lease, long flaggedTaskId, long primaryConfigId, String item) {
    try {
      TriageVerdict verdict = Triage.parse(primary.chat(lease.taskId(), primaryConfigId, Triage.prompt(item))
          .content());
      rechecks.recordOutcome(flaggedTaskId, verdict, OffsetDateTime.now(clock));
      return Optional.of(verdict);
    } catch (PrimaryUnavailable | QwenException e) {
      engine.defer(lease, waitReason(e), backoff(lease));
      return Optional.empty();
    }
  }

  /**
   * Semantic work on the primary. On outage the checkpoint is stored and the task waits, unless the fallback is
   * qualified for semantic work. Empty when the task was deferred.
   */
  public Optional<ChatResult> semantic(Lease lease, long primaryConfigId, long fallbackConfigId,
      List<Message> messages, String checkpointJson) {
    try {
      return Optional.of(primary.chat(lease.taskId(), primaryConfigId, messages));
    } catch (PrimaryUnavailable | QwenException e) {
      String down = waitReason(e);
      if (busy(e)) {
        wait(lease, checkpointJson, down);
        return Optional.empty();
      }
      if (fallback.authority() == Authority.SEMANTIC_QUALIFIED) {
        try {
          return Optional.of(fallback.complete(lease.taskId(), fallbackConfigId, messages));
        } catch (QwenException f) {
          wait(lease, checkpointJson, down + "; fallback failed: " + f.kind());
          return Optional.empty();
        }
      }
      wait(lease, checkpointJson, down + "; semantic work needs the primary (fallback authority "
          + fallback.authority() + ")");
      return Optional.empty();
    }
  }

  /** Once the primary is reachable again: one TRIAGE_RECHECK task per flagged fallback verdict. */
  @Scheduled(fixedDelayString = "${smg.ai.fallback.recheck-interval:PT1M}")
  public int requeueRechecks() {
    if (!primary.available()) {
      return 0;
    }
    List<FallbackRecheck.Pending> pending = rechecks.pending();
    for (FallbackRecheck.Pending p : pending) {
      String fingerprint = "fallback-recheck:" + p.taskId();
      long id;
      try {
        id = engine.create(fingerprint, RECHECK_TYPE, 0, Set.of());
      } catch (DuplicateKeyException e) {
        id = rechecks.taskByFingerprint(fingerprint); // created before a crash; only the flag was not updated
      }
      rechecks.markRequeued(p.taskId(), id, OffsetDateTime.now(clock));
    }
    return pending.size();
  }

  /** defer-for doubled per consecutive deferral of this task, capped (an outage never fails the task). */
  private Duration backoff(Lease lease) {
    return primary.deferFor(props.deferFor(), lease.attempt());
  }

  private void wait(Lease lease, String checkpointJson, String reason) {
    engine.checkpoint(lease, checkpointJson);
    engine.defer(lease, reason, backoff(lease));
  }

  /**
   * Why the task waits: slot contention (NO_SLOT, the primary is healthy but busy), breaker open, or the kind of the
   * last retryable failure. Non-retryable failures are rethrown.
   */
  public static String waitReason(RuntimeException e) {
    if (e instanceof QwenException q) {
      if (!q.kind().defers()) {
        throw q;
      }
      String prefix = busy(e) ? "PRIMARY_BUSY " : q.kind().retryable() ? "PRIMARY_UNAVAILABLE " : "PRIMARY_BAD_RESPONSE ";
      return prefix + q.kind();
    }
    return "PRIMARY_UNAVAILABLE BREAKER_OPEN";
  }

  /** NO_SLOT: all Qwen slots are in use. Contention, not an outage. */
  private static boolean busy(RuntimeException e) {
    return e instanceof QwenException q && q.kind() == QwenException.Kind.NO_SLOT;
  }
}
