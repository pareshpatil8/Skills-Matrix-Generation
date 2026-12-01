package com.smg.orchestration;

import com.smg.audit.AuditService;
import com.smg.events.Outbox;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.ToIntFunction;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
  static final String DEPENDENCY_CANCELLED = "DEPENDENCY_CANCELLED";
  static final String DEPENDENCY_FAILED = "DEPENDENCY_FAILED";

  public record Attachment(long taskId, boolean created) {}

  private record Row(long id, String state, String lastError) {}

  private static final String RUN_TASKS = "(SELECT task_id FROM task_subscriber WHERE run_id = ? AND status = 'ACTIVE')";

  private final JdbcClient jdbc;
  private final Outbox outbox;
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
    this.outbox = new Outbox(dataSource);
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

  /**
   * Same as {@link #submitOrAttach} for a run that already exists, but inside the caller's transaction, so the
   * subscription commits or rolls back with the caller's change.
   */
  public Attachment attachInTransaction(long runId, TaskSpec spec) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("attachInTransaction must run in the caller's transaction");
    }
    return attachOrCreate(runId, spec);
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
      lockInOrder(jdbc.sql("SELECT id FROM analysis_task WHERE id IN " + RUN_TASKS + " ORDER BY id").param(runId)
          .query(Long.class).list());
      int cancelled = jdbc.sql("UPDATE analysis_task SET state = 'CANCELED', lease_owner = NULL, lease_until = NULL, "
              + "updated_at = ? WHERE id IN " + RUN_TASKS + " AND state NOT IN ('SUCCEEDED', 'FAILED_TERMINAL', "
              + "'QUARANTINED', 'CANCELED') AND NOT EXISTS (SELECT 1 FROM task_subscriber s "
              + "WHERE s.task_id = analysis_task.id AND s.status = 'ACTIVE' AND s.run_id <> ?)")
          .params(now, runId, runId).update();
      // Safety net (the attach invariant normally prevents it): never leave a dependent waiting on a cancelled task.
      engine.failOrphans(now);
      // While the subscriptions are still ACTIVE, so this run's followers (and the other runs' failed orphans) see it.
      outbox.publishTasks(now, now);
      jdbc.sql("UPDATE task_subscriber SET status = 'CANCELLED' WHERE run_id = ? AND status = 'ACTIVE'")
          .param(runId).update();
      return cancelled;
    });
  }

  /**
   * Re-queues the run's FAILED_TERMINAL tasks that still have operator retries left; returns how many. Dependents
   * that failed only because of such a parent wait for it again.
   */
  public int retry(long runId, String actor) {
    return control("RETRY", runId, actor, now -> {
      int requeued = jdbc.sql("UPDATE analysis_task SET state = 'READY', "
              + "attempt_count = 0, manual_retries = manual_retries + 1, updated_at = ? WHERE state = 'FAILED_TERMINAL' "
              + "AND manual_retries < ? AND (last_error IS NULL OR last_error NOT IN (?, ?)) AND id IN " + RUN_TASKS)
          .params(now, MAX_MANUAL_RETRIES, DEPENDENCY_CANCELLED, DEPENDENCY_FAILED, runId).update();
      // Dependents failed below a parent that is no longer failed wait again (their own dependents next round).
      while (jdbc.sql("UPDATE analysis_task SET state = 'PENDING', attempt_count = 0, last_error = NULL, "
          + "pending_deps = (SELECT COUNT(*) FROM task_dependency d JOIN analysis_task p ON p.id = d.depends_on_id "
          + "WHERE d.task_id = analysis_task.id AND p.state <> 'SUCCEEDED'), updated_at = ? "
          + "WHERE state = 'FAILED_TERMINAL' AND last_error = ? AND id IN " + RUN_TASKS
          + " AND NOT EXISTS (SELECT 1 FROM task_dependency d JOIN analysis_task p ON p.id = d.depends_on_id "
          + "WHERE d.task_id = analysis_task.id AND p.state IN ('FAILED_TERMINAL', 'CANCELED'))")
          .params(now, DEPENDENCY_FAILED, runId).update() > 0) {
        continue;
      }
      outbox.publishTasks(now, now);
      return requeued;
    });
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
        OffsetDateTime now = now();
        int changed = work.applyAsInt(now);
        outbox.publishRun(runId, Outbox.RUN_CONTROL, "{\"action\":\"" + action + "\",\"tasks\":" + changed + "}", now);
        return changed;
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

  /**
   * Invariant: a run subscribed to a task is ACTIVE on all its transitive dependencies, so a shared dependency is
   * never cancelled while a dependent still has an active run. Locks (run, then tasks by ascending id) are all
   * taken before anything changes; dependencies have lower ids, so they are revived before their dependents.
   */
  private Attachment attachOrCreate(long runId, TaskSpec spec) {
    lockRun(runId);
    Optional<Long> existing = jdbc.sql("SELECT id FROM analysis_task WHERE compatibility_fingerprint = ?")
        .param(spec.fingerprint()).query(Long.class).optional();
    Set<Long> closure = closure(existing.isPresent() ? Set.of(existing.get()) : spec.dependsOn());
    List<Row> locked = lockInOrder(closure);
    OffsetDateTime now = now();
    Long createdId = existing.isPresent() ? null
        : engine.create(spec.fingerprint(), spec.taskType(), spec.priority(), spec.dependsOn());
    for (Row row : locked) {
      if (row.state().equals(TaskState.CANCELED.name())
          || DEPENDENCY_CANCELLED.equals(row.lastError())) { // only ever set on FAILED_TERMINAL; revive clears it
        revive(row.id(), now);
      }
      subscribe(row.id(), runId);
    }
    if (createdId != null) {
      subscribe(createdId, runId);
      outbox.publishTask(createdId, now);
    }
    for (Row row : locked) {
      outbox.publishTask(row.id(), now); // the run's initial state for every task it now follows
    }
    return new Attachment(createdId != null ? createdId : existing.get(), createdId != null);
  }

  /** One row at a time in id order: Oracle does not lock a multi-row FOR UPDATE in ORDER BY order. */
  private List<Row> lockInOrder(Collection<Long> ids) {
    List<Row> rows = new ArrayList<>();
    for (Long id : new TreeSet<>(ids)) { // an unknown id yields no row; TaskEngine.create rejects it
      rows.addAll(jdbc.sql("SELECT id, state, last_error FROM analysis_task WHERE id = ? FOR UPDATE").param(id)
          .query((rs, n) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3))).list());
    }
    return rows;
  }

  /** The tasks themselves plus everything they transitively depend on. */
  private Set<Long> closure(Set<Long> roots) {
    Set<Long> seen = new TreeSet<>(roots);
    Deque<Long> todo = new ArrayDeque<>(roots);
    while (!todo.isEmpty()) {
      for (Long dep : jdbc.sql("SELECT depends_on_id FROM task_dependency WHERE task_id = ?").param(todo.poll())
          .query(Long.class).list()) {
        if (seen.add(dep)) {
          todo.add(dep);
        }
      }
    }
    return seen;
  }

  private void subscribe(long taskId, long runId) {
    int reactivated = jdbc.sql("UPDATE task_subscriber SET status = 'ACTIVE' WHERE task_id = ? AND run_id = ?")
        .params(taskId, runId).update();
    if (reactivated == 0) {
      jdbc.sql("INSERT INTO task_subscriber (task_id, run_id, status, subscribed_at) VALUES (?, ?, 'ACTIVE', ?)")
          .params(taskId, runId, now()).update();
    }
  }

  private void revive(long taskId, OffsetDateTime now) {
    long unfinished = jdbc.sql("SELECT COUNT(*) FROM task_dependency d JOIN analysis_task p ON p.id = d.depends_on_id "
        + "WHERE d.task_id = ? AND p.state <> 'SUCCEEDED'").param(taskId).query(Long.class).single();
    jdbc.sql("UPDATE analysis_task SET state = ?, pending_deps = ?, attempt_count = 0, manual_retries = 0, "
            + "last_error = NULL, updated_at = ? WHERE id = ?")
        .params(unfinished > 0 ? "PENDING" : "READY", unfinished, now, taskId).update();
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
