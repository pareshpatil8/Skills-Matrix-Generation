package com.smg.scoring;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.DENIED;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.ToIntBiFunction;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;

/**
 * Methodology lifecycle (PR-F041): DRAFT -> PENDING (submit); PENDING -> ACTIVE (approve) or DRAFT (reject), each
 * with a recorded decision by a user other than the submitter. Activation is prospective, retires the previous ACTIVE
 * version, is audited and enqueues re-scoring from stored observations (PR-F042; SCORE never calls Qwen), all in one
 * transaction.
 */
@Service
class MethodologyService {
  private record Version(String name, String status, Long submittedBy) {
  }

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final AuditService audit;
  private final ScoringTask scoring;
  private final Clock clock;

  MethodologyService(JdbcClient jdbc, PlatformTransactionManager txManager, AuditService audit, ScoringTask scoring,
      Clock clock) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txManager);
    this.audit = audit;
    this.scoring = scoring;
    this.clock = clock;
  }

  void submit(long id, String actor) {
    tx.executeWithoutResult(s -> {
      Version v = lock(id);
      if (!v.status().equals("DRAFT")) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a DRAFT methodology can be submitted");
      }
      try {
        Methodology.load(jdbc, id);
      } catch (JacksonException e) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "Methodology params are invalid");
      }
      jdbc.sql("UPDATE methodology_version SET status = 'PENDING', submitted_by = ? WHERE id = ?")
          .params(userId(actor), id).update();
      audit.record(CONFIG, "METHODOLOGY_SUBMITTED", SUCCESS, actor, "METHODOLOGY", String.valueOf(id), v.name());
    });
  }

  /** Approves and activates; returns the number of re-scoring tasks enqueued in the same transaction. */
  int approve(long id, String actor) {
    return decide(id, actor, "APPROVED", null, (v, now) -> {
      jdbc.sql("UPDATE methodology_version SET status = 'RETIRED', active_slot = NULL WHERE status = 'ACTIVE'")
          .update();
      jdbc.sql("UPDATE methodology_version SET status = 'ACTIVE', active_slot = 1, activated_at = ? WHERE id = ?")
          .params(now, id).update();
      audit.record(CONFIG, "METHODOLOGY_ACTIVATED", SUCCESS, actor, "METHODOLOGY", String.valueOf(id), v.name());
      return rescore(id);
    });
  }

  /** PENDING back to DRAFT with a recorded rationale. */
  void reject(long id, String actor, String rationale) {
    decide(id, actor, "REJECTED", rationale, (v, now) -> {
      jdbc.sql("UPDATE methodology_version SET status = 'DRAFT' WHERE id = ?").param(id).update();
      audit.record(CONFIG, "METHODOLOGY_REJECTED", SUCCESS, actor, "METHODOLOGY", String.valueOf(id), rationale);
      return 0;
    });
  }

  /**
   * Records a decision on a PENDING version by someone other than its submitter, then applies {@code outcome}, all in
   * one transaction. A refused self-decision is audited after the rollback.
   */
  private int decide(long id, String actor, String decision, String rationale,
      ToIntBiFunction<Version, OffsetDateTime> outcome) {
    try {
      return tx.execute(s -> {
        // All version rows are locked in id order, so concurrent decisions queue up instead of deadlocking.
        jdbc.sql("SELECT id FROM methodology_version ORDER BY id FOR UPDATE").query(Long.class).list();
        Version v = lock(id);
        if (!v.status().equals("PENDING")) {
          throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a PENDING methodology can be decided");
        }
        long approver = userId(actor);
        if (Long.valueOf(approver).equals(v.submittedBy())) {
          throw new ResponseStatusException(HttpStatus.FORBIDDEN,
              "The submitter cannot decide on their own methodology");
        }
        OffsetDateTime now = OffsetDateTime.now(clock);
        jdbc.sql("INSERT INTO method_approval (methodology_version_id, approver, decision, decided_at, rationale) "
            + "VALUES (?, ?, ?, ?, ?)").params(id, approver, decision, now, rationale).update();
        return outcome.applyAsInt(v, now);
      });
    } catch (ResponseStatusException e) {
      if (e.getStatusCode().equals(HttpStatus.FORBIDDEN)) {
        audit.record(CONFIG, "METHODOLOGY_" + decision, DENIED, actor, "METHODOLOGY", String.valueOf(id),
            e.getReason());
      }
      throw e;
    }
  }

  /**
   * One SCORE task per scope already scored, attached to that scope's latest run, in the activation transaction.
   * shortcut: reuses the latest run until T23 adds assessment_run; then activation should open its own re-score run.
   */
  private int rescore(long id) {
    Map<String, Long> latestRun = new TreeMap<>();
    jdbc.sql("SELECT s.run_id, t.compatibility_fingerprint FROM analysis_task t "
        + "JOIN task_subscriber s ON s.task_id = t.id WHERE t.task_type = ?").param(ScoringTask.TASK_TYPE)
        .query(rs -> {
          latestRun.merge(rs.getString(2).split(":", 4)[3], rs.getLong(1), Math::max);
        });
    latestRun.forEach((scope, run) -> scoring.enqueue(run, id, scope));
    return latestRun.size();
  }

  private Version lock(long id) {
    return jdbc.sql("SELECT name, status, submitted_by FROM methodology_version WHERE id = ? FOR UPDATE").param(id)
        .query(Version.class).optional()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown methodology version"));
  }

  private long userId(String username) {
    return jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(username).query(Long.class).single();
  }
}
