package com.smg.events;

import java.time.OffsetDateTime;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Transactional outbox writer (DRD §11.2). Every method must run inside the transaction that changes the state, so
 * an event exists iff that transaction commits. Each call first locks the single progress_event_lock row; the lock
 * lasts until commit, so event ids become visible in id order. Callers must therefore publish as the LAST step of
 * their transaction (after all their other row locks) to keep lock order deadlock free.
 */
public class Outbox {
  public static final String TASK_STATUS = "TASK_STATUS";
  public static final String RUN_CONTROL = "RUN_CONTROL";

  private final JdbcClient jdbc;

  public Outbox(DataSource dataSource) {
    this.jdbc = JdbcClient.create(dataSource);
  }

  /** One event for a run; {@code stateJson} must be a JSON object built by the caller from trusted values. */
  public void publishRun(long runId, String type, String stateJson, OffsetDateTime now) {
    lock();
    jdbc.sql("INSERT INTO progress_event (run_id, event_type, state_json, created_at) VALUES (?, ?, ?, ?)")
        .params(runId, type, stateJson, now).update();
  }

  /** Current status of every task whose updated_at is {@code stamp}, once per run with an ACTIVE subscription. */
  public void publishTasks(OffsetDateTime stamp, OffsetDateTime now) {
    publishTasks("t.updated_at = ?", stamp, now);
  }

  /** Current status of one task, once per run with an ACTIVE subscription. */
  public void publishTask(long taskId, OffsetDateTime now) {
    publishTasks("t.id = ?", taskId, now);
  }

  private void publishTasks(String where, Object param, OffsetDateTime now) {
    lock();
    jdbc.sql("INSERT INTO progress_event (run_id, event_type, state_json, created_at) "
            + "SELECT s.run_id, '" + TASK_STATUS + "', '{\"taskId\":' || t.id || ',\"state\":\"' "
            + "|| t.state || '\"}', ? FROM analysis_task t "
            + "JOIN task_subscriber s ON s.task_id = t.id AND s.status = 'ACTIVE' WHERE " + where
            + " ORDER BY t.id, s.run_id")
        .params(now, param).update();
  }

  private void lock() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("outbox events must be written in the state-changing transaction");
    }
    jdbc.sql("SELECT id FROM progress_event_lock WHERE id = 1 FOR UPDATE").query(Long.class).single();
  }
}
