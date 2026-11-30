package com.smg.orchestration;

import com.smg.audit.AuditService;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.function.ToIntFunction;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Task deduplication across runs (PR-F014) and run-level job controls (PR-F015). Lock order everywhere: run_control
 * row, then task rows by id, so concurrent cancel/attach on shared tasks serialise instead of deadlocking.
 * Cancelling a run never touches a task that another run still needs.
 */
@Service
public class JobService {
  /** Operator retries allowed per task, on top of the automatic attempts. */
  static final int MAX_MANUAL_RETRIES = 3;

  public record Attachment(long taskId, boolean created) {}

  private record Row(long id, String state) {}

  private static final String RUN_TASKS = "(SELECT task_id FROM task_subscriber WHERE run_id = ? AND status = 'ACTIVE')";

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final TaskEngine engine;
  private final AuditService audit;
  private final Clock clock;

  @Autowired
  public JobService(DataSource dataSource, PlatformTransactionManager txManager, TaskEngine engine,
      AuditService audit) {
    this(dataSource, txManager, engine, audit, Clock.systemUTC());
  }

  JobService(DataSource dataSource, PlatformTransactionManager txManager, TaskEngine engine, AuditService audit,
      Clock clock) {
    this.jdbc = JdbcClient.create(dataSource);
    this.tx = new TransactionTemplate(txManager);
    this.engine = engine;
    this.audit = audit;
    this.clock = clock;
  }

  /**
   * Subscribes the run to the task with this fingerprint, creating the task only if none exists. A cancelled task is
   * revived (the fingerprint is unique, so it cannot be created again); failed ones stay failed until retried.
   * Two concurrent first submits: one insert wins, the other hits the unique constraint and attaches on retry.
   */
  public Attachment submitOrAttach(long runId, TaskSpec spec) {
    ensureRun(runId);
    try {
      return tx.execute(s -> attachOrCreate(runId, spec));
    } catch (DuplicateKeyException lostRace) {
      return tx.execute(s -> attachOrCreate(runId, spec));
    }
  }

  public int pause(long runId, String actor) {
    return control("PAUSE", runId, actor, now -> {
      jdbc.sql("UPDATE run_control SET paused = 1 WHERE run_id = ?").param(runId).update();
      return countTasks(runId);
    });
  }

  public int resume(long runId, String actor) {
    return control("RESUME", runId, actor, now -> {
      jdbc.sql("UPDATE run_control SET paused = 0 WHERE run_id = ?").param(runId).update();
      return countTasks(runId);
    });
  }

  /** Returns the number of tasks actually cancelled; tasks other runs still need keep running. */
  public int cancel(long runId, String actor) {
    return control("CANCEL", runId, actor, now -> {
      jdbc.sql("SELECT id FROM analysis_task WHERE id IN " + RUN_TASKS + " ORDER BY id FOR UPDATE")
          .param(runId).query(Long.class).list();
      int cancelled = jdbc.sql("UPDATE analysis_task SET state = 'CANCELED', lease_owner = NULL, lease_until = NULL, "
              + "updated_at = ? WHERE id IN " + RUN_TASKS + " AND state NOT IN ('SUCCEEDED', 'FAILED_TERMINAL', "
              + "'QUARANTINED', 'CANCELED') AND NOT EXISTS (SELECT 1 FROM task_subscriber s "
              + "WHERE s.task_id = analysis_task.id AND s.status = 'ACTIVE' AND s.run_id <> ?)")
          .params(now, runId, runId).update();
      jdbc.sql("UPDATE task_subscriber SET status = 'CANCELLED' WHERE run_id = ? AND status = 'ACTIVE'")
          .param(runId).update();
      return cancelled;
    });
  }

  /** Re-queues the run's FAILED_TERMINAL tasks that still have operator retries left; returns how many. */
  public int retry(long runId, String actor) {
    return control("RETRY", runId, actor, now -> jdbc.sql("UPDATE analysis_task SET state = 'READY', "
            + "attempt_count = 0, manual_retries = manual_retries + 1, updated_at = ? WHERE state = 'FAILED_TERMINAL' "
            + "AND manual_retries < ? AND id IN " + RUN_TASKS)
        .params(now, MAX_MANUAL_RETRIES, runId).update());
  }

  /** Sets the claim priority of the run's unclaimed tasks (higher first); returns how many changed. */
  public int reprioritize(long runId, int priority, String actor) {
    return control("REPRIORITIZE", runId, actor, now -> jdbc.sql("UPDATE analysis_task SET priority = ?, "
            + "updated_at = ? WHERE state IN ('PENDING', 'READY', 'RETRY_WAIT') AND id IN " + RUN_TASKS)
        .params(priority, now, runId).update());
  }

  private int control(String action, long runId, String actor, ToIntFunction<OffsetDateTime> work) {
    int affected;
    try {
      affected = tx.execute(s -> {
        lockRun(runId);
        return work.applyAsInt(now());
      });
    } catch (RunNotFoundException e) {
      audit.record(AuditService.Category.JOB_CONTROL, action, AuditService.Outcome.FAILURE, actor, "RUN",
          String.valueOf(runId), "run not found");
      throw e;
    }
    audit.record(AuditService.Category.JOB_CONTROL, action, AuditService.Outcome.SUCCESS, actor, "RUN",
        String.valueOf(runId), "tasks=" + affected);
    return affected;
  }

  private Attachment attachOrCreate(long runId, TaskSpec spec) {
    lockRun(runId);
    Optional<Row> existing = jdbc.sql("SELECT id, state FROM analysis_task WHERE compatibility_fingerprint = ? "
            + "FOR UPDATE").param(spec.fingerprint())
        .query((rs, n) -> new Row(rs.getLong(1), rs.getString(2))).optional();
    boolean created = existing.isEmpty();
    long taskId;
    if (created) {
      taskId = engine.create(spec.fingerprint(), spec.taskType(), spec.priority(), spec.dependsOn());
    } else {
      taskId = existing.get().id();
      if (existing.get().state().equals(TaskState.CANCELED.name())) {
        revive(taskId);
      }
    }
    int reactivated = jdbc.sql("UPDATE task_subscriber SET status = 'ACTIVE' WHERE task_id = ? AND run_id = ?")
        .params(taskId, runId).update();
    if (reactivated == 0) {
      jdbc.sql("INSERT INTO task_subscriber (task_id, run_id, status, subscribed_at) VALUES (?, ?, 'ACTIVE', ?)")
          .params(taskId, runId, now()).update();
    }
    return new Attachment(taskId, created);
  }

  private void revive(long taskId) {
    long unfinished = jdbc.sql("SELECT COUNT(*) FROM task_dependency d JOIN analysis_task p ON p.id = d.depends_on_id "
        + "WHERE d.task_id = ? AND p.state <> 'SUCCEEDED'").param(taskId).query(Long.class).single();
    jdbc.sql("UPDATE analysis_task SET state = ?, pending_deps = ?, attempt_count = 0, manual_retries = 0, "
            + "updated_at = ? WHERE id = ?")
        .params(unfinished > 0 ? "PENDING" : "READY", unfinished, now(), taskId).update();
  }

  /** Own transaction: a lost insert race must not poison the caller's. */
  private void ensureRun(long runId) {
    try {
      tx.executeWithoutResult(s -> jdbc.sql("INSERT INTO run_control (run_id) VALUES (?)").param(runId).update());
    } catch (DuplicateKeyException alreadyThere) {
      // another submit registered the run first
    }
  }

  private void lockRun(long runId) {
    if (jdbc.sql("SELECT run_id FROM run_control WHERE run_id = ? FOR UPDATE").param(runId).query(Long.class)
        .optional().isEmpty()) {
      throw new RunNotFoundException(runId);
    }
  }

  private int countTasks(long runId) {
    return jdbc.sql("SELECT COUNT(*) FROM task_subscriber WHERE run_id = ? AND status = 'ACTIVE'").param(runId)
        .query(Integer.class).single();
  }

  // Columns hold microseconds (see TaskEngine).
  private OffsetDateTime now() {
    return OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
  }
}
