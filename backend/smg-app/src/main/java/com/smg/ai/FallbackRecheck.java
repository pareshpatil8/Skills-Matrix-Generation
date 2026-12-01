package com.smg.ai;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Fallback verdicts that dropped work and must be re-checked by the primary after recovery (PR-F020). */
class FallbackRecheck {
  record Pending(long taskId, TriageVerdict verdict) {}

  private final JdbcClient jdbc;

  FallbackRecheck(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /** Flags a SKIP or LOW_VALUE verdict; a task flagged before keeps its first flag. */
  void flag(long taskId, TriageVerdict verdict, long attemptId) {
    if (verdict == TriageVerdict.ANALYSE_WITH_PRIMARY) {
      return;
    }
    try {
      jdbc.sql("INSERT INTO fallback_recheck (task_id, verdict, fallback_attempt_id) VALUES (?, ?, ?)")
          .params(taskId, verdict.name(), attemptId).update();
    } catch (DuplicateKeyException e) {
      // already flagged
    }
  }

  List<Pending> pending() {
    return jdbc.sql("SELECT task_id, verdict FROM fallback_recheck WHERE requeued_at IS NULL ORDER BY task_id")
        .query((rs, n) -> new Pending(rs.getLong(1), TriageVerdict.valueOf(rs.getString(2)))).list();
  }

  void markRequeued(long taskId, long recheckTaskId, OffsetDateTime at) {
    jdbc.sql("UPDATE fallback_recheck SET recheck_task_id = ?, requeued_at = ? WHERE task_id = ?")
        .params(recheckTaskId, at.withOffsetSameInstant(ZoneOffset.UTC), taskId).update();
  }

  /** The primary's verdict on a flagged item; a repeated recheck overwrites it. */
  void recordOutcome(long taskId, TriageVerdict verdict, OffsetDateTime at) {
    jdbc.sql("UPDATE fallback_recheck SET primary_verdict = ?, rechecked_at = ? WHERE task_id = ?")
        .params(verdict.name(), at.withOffsetSameInstant(ZoneOffset.UTC), taskId).update();
  }

  long taskByFingerprint(String fingerprint) {
    return jdbc.sql("SELECT id FROM analysis_task WHERE compatibility_fingerprint = ?").param(fingerprint)
        .query(Long.class).single();
  }
}
