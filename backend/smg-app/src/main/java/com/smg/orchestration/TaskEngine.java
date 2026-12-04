package com.smg.orchestration;

import static com.smg.orchestration.TaskState.FAILED_TERMINAL;
import static com.smg.orchestration.TaskState.RETRY_WAIT;
import static com.smg.orchestration.TaskState.RUNNING;
import static com.smg.orchestration.TaskState.SUCCEEDED;
import static com.smg.orchestration.TaskState.VALIDATING;

import com.smg.events.Outbox;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Durable task DAG with leases and checkpoints (DRD §5.4, §7.1, §7.3; PR-F014, PR-F016). Every public mutation is
 * one short transaction. Holder operations lock the task row, then check owner, attempt and lease expiry.
 */
public class TaskEngine {
  static final int MAX_JSON_CHARS = 32_768;
  static final int MAX_ERROR_CHARS = 2_000;
  static final int MAX_REASON_CHARS = 256;

  // No FETCH FIRST with SKIP LOCKED (ORA-02014): the cursor is capped at one row instead; Oracle locks as it fetches.
  private static final String CLAIMABLE = "state IN ('READY', 'RETRY_WAIT') "
      + "AND (lease_until IS NULL OR lease_until <= ?) "
      // Claimable unless every ACTIVE subscriber run is paused; a task nobody subscribes to is always claimable.
      + "AND (NOT EXISTS (SELECT 1 FROM task_subscriber s WHERE s.task_id = analysis_task.id AND s.status = 'ACTIVE') "
      + "OR EXISTS (SELECT 1 FROM task_subscriber s JOIN run_control r ON r.run_id = s.run_id "
      + "WHERE s.task_id = analysis_task.id AND s.status = 'ACTIVE' AND r.paused = 0))";
  private static final String CLAIM_SQL = "SELECT id FROM analysis_task WHERE " + CLAIMABLE
      + " ORDER BY priority DESC, id FOR UPDATE SKIP LOCKED";
  // The UPDATE repeats the predicate and is the arbiter: SKIP LOCKED only spreads workers over candidates.
  private static final String CLAIM_UPDATE_SQL = "UPDATE analysis_task SET state = 'LEASED', lease_owner = ?, "
      + "lease_until = ?, attempt_count = attempt_count + 1, deferred_reason = NULL, updated_at = ? "
      + "WHERE id = ? AND " + CLAIMABLE;
  // A dependent's counter only includes dependencies that had not SUCCEEDED when it was created (rows locked then).
  private static final String RELEASE_SQL = "UPDATE analysis_task SET pending_deps = pending_deps - 1, "
      + "state = CASE WHEN pending_deps = 1 THEN 'READY' ELSE 'PENDING' END, updated_at = ? "
      + "WHERE state = 'PENDING' AND id IN (SELECT task_id FROM task_dependency WHERE depends_on_id = ?)";
  private static final String RECOVER_SQL = "UPDATE analysis_task SET "
      + "state = CASE WHEN attempt_count < max_attempts THEN 'READY' ELSE 'FAILED_TERMINAL' END, "
      + "last_error = CASE WHEN attempt_count < max_attempts THEN last_error "
      + "ELSE 'lease expired; retry budget exhausted' END, "
      + "lease_owner = NULL, lease_until = NULL, updated_at = ? "
      + "WHERE state IN ('LEASED', 'RUNNING', 'VALIDATING', 'FALLBACK_RUNNING') AND lease_until <= ?";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private record Held(TaskState state, String owner, int attempt, int maxAttempts, OffsetDateTime until) {
  }

  private final JdbcClient jdbc;
  private final Outbox outbox;
  private final JdbcTemplate claimQuery;
  private final TransactionTemplate tx;
  private final OrchestrationProperties props;
  private final Clock clock;

  @Autowired
  public TaskEngine(DataSource dataSource, PlatformTransactionManager txManager, OrchestrationProperties props) {
    this(dataSource, txManager, props, Clock.systemUTC());
  }

  TaskEngine(DataSource dataSource, PlatformTransactionManager txManager, OrchestrationProperties props, Clock clock) {
    this.jdbc = JdbcClient.create(dataSource);
    this.outbox = new Outbox(dataSource);
    this.claimQuery = new JdbcTemplate(dataSource);
    this.claimQuery.setMaxRows(1);
    this.tx = new TransactionTemplate(txManager);
    this.props = props;
    this.clock = clock;
  }

  /**
   * Creates a task depending on existing tasks. Edges only point at tasks that already exist and the new id cannot
   * be referenced yet, so the graph stays acyclic by construction; unknown ids are rejected.
   */
  public long create(String fingerprint, String taskType, int priority, Set<Long> dependsOn) {
    return inTx(now -> {
      List<String> depStates = dependsOn.isEmpty() ? List.of()
          : jdbc.sql("SELECT state FROM analysis_task WHERE id IN (:ids) ORDER BY id FOR UPDATE")
              .param("ids", dependsOn).query(String.class).list();
      if (depStates.size() != dependsOn.size()) {
        throw new IllegalArgumentException("unknown dependency among " + dependsOn);
      }
      long pending = depStates.stream().filter(s -> !s.equals(SUCCEEDED.name())).count();
      KeyHolder key = new GeneratedKeyHolder();
      jdbc.sql("INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, priority, pending_deps, "
              + "max_attempts, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
          .params(fingerprint, taskType, pending > 0 ? "PENDING" : "READY", priority, pending, props.maxAttempts(),
              now, now)
          .update(key, "id");
      long id = key.getKey().longValue();
      for (Long dep : dependsOn) {
        jdbc.sql("INSERT INTO task_dependency (task_id, depends_on_id) VALUES (?, ?)").params(id, dep).update();
      }
      return id;
    });
  }

  /** Claims the highest-priority READY task (dependencies all SUCCEEDED) or RETRY_WAIT task whose backoff ended. */
  public Optional<Lease> claimNext(String workerId, Duration leaseDuration) {
    if (workerId.isBlank() || !leaseDuration.isPositive()) {
      throw new IllegalArgumentException("worker id must be non-blank and lease duration positive");
    }
    return inTx(now -> {
      Long id = candidate(now);
      if (id == null || jdbc.sql(CLAIM_UPDATE_SQL).params(workerId, now.plus(leaseDuration), now, id, now).update() == 0) {
        return Optional.empty();
      }
      outbox.publishTask(id, now);
      return Optional.of(jdbc.sql("SELECT compatibility_fingerprint, task_type, attempt_count, checkpoint_json "
              + "FROM analysis_task WHERE id = ?").param(id)
          .query((rs, n) -> new Lease(id, workerId, rs.getInt(3), leaseDuration, rs.getString(1), rs.getString(2),
              rs.getString(4)))
          .single());
    });
  }

  /** Extends the lease by its original duration; throws LeaseLostException if the caller no longer holds it. */
  public void heartbeat(Lease lease) {
    inTxVoid(now -> {
      lockHeld(lease, now);
      jdbc.sql("UPDATE analysis_task SET lease_until = ?, updated_at = ? WHERE id = ?")
          .params(now.plus(lease.leaseDuration()), now, lease.taskId()).update();
    });
  }

  /** Persists a resume cursor (JSON object). A later attempt receives it in {@link Lease#checkpointJson()}. */
  public void checkpoint(Lease lease, String cursorJson) {
    String cursor = jsonObject(cursorJson);
    inTxVoid(now -> {
      lockHeld(lease, now);
      jdbc.sql("UPDATE analysis_task SET checkpoint_json = ?, updated_at = ? WHERE id = ?")
          .params(cursor, now, lease.taskId()).update();
    });
  }

  /** LEASED -> RUNNING. */
  public void start(Lease lease) {
    advance(lease, RUNNING);
  }

  /** RUNNING -> VALIDATING. */
  public void beginValidation(Lease lease) {
    advance(lease, VALIDATING);
  }

  /** VALIDATING -> SUCCEEDED, releases the lease and makes dependents whose last dependency this was READY. */
  public void complete(Lease lease, String resultJson) {
    String result = jsonObject(resultJson);
    inTxVoid(now -> {
      requireTransition(lease, lockHeld(lease, now).state(), SUCCEEDED);
      jdbc.sql("UPDATE analysis_task SET state = 'SUCCEEDED', lease_owner = NULL, lease_until = NULL, "
              + "result_json = ?, updated_at = ? WHERE id = ?")
          .params(result, now, lease.taskId()).update();
      jdbc.sql(RELEASE_SQL).params(now, lease.taskId()).update();
      outbox.publishTasks(now, now); // this task and the dependents it released
    });
  }

  /** Retryable failure with budget left -> RETRY_WAIT until the backoff ends; otherwise FAILED_TERMINAL. */
  public void fail(Lease lease, String error, boolean retryable) {
    String bounded = error.substring(0, Math.min(error.length(), MAX_ERROR_CHARS));
    inTxVoid(now -> {
      Held held = lockHeld(lease, now);
      // A held lease implies LEASED/RUNNING/VALIDATING (ck_task_lease); each may move to RETRY_WAIT or FAILED_TERMINAL.
      boolean retry = retryable && held.attempt() < held.maxAttempts();
      jdbc.sql("UPDATE analysis_task SET state = ?, lease_owner = NULL, lease_until = ?, last_error = ?, "
              + "updated_at = ? WHERE id = ?")
          .params(retry ? RETRY_WAIT.name() : FAILED_TERMINAL.name(),
              retry ? now.plus(props.backoffAfter(held.attempt())) : null, bounded, now, lease.taskId())
          .update();
      if (retry) {
        outbox.publishTask(lease.taskId(), now);
      } else {
        failOrphans(now);
        outbox.publishTasks(now, now); // this task and the dependents it failed
      }
    });
  }

  /**
   * The task cannot run now for a reason that is not its fault (for example the primary model is down and the work
   * may not go to the fallback): RETRY_WAIT until {@code retryAfter} has passed, with {@code reason} stored in
   * deferred_reason. The checkpoint is kept and the attempt does not count against the retry budget, until
   * max_attempts reaches the configured ceiling; after that deferrals wait without growing it.
   */
  public void defer(Lease lease, String reason, Duration retryAfter) {
    if (reason.isBlank() || !retryAfter.isPositive()) {
      throw new IllegalArgumentException("defer needs a reason and a positive delay");
    }
    String bounded = reason.substring(0, Math.min(reason.length(), MAX_REASON_CHARS));
    inTxVoid(now -> {
      lockHeld(lease, now);
      jdbc.sql("UPDATE analysis_task SET state = 'RETRY_WAIT', lease_owner = NULL, lease_until = ?, "
              + "max_attempts = CASE WHEN max_attempts < ? THEN max_attempts + 1 ELSE max_attempts END, "
              + "attempt_count = CASE WHEN max_attempts < ? THEN attempt_count ELSE attempt_count - 1 END, "
              + "deferred_reason = ?, updated_at = ? WHERE id = ?")
          .params(now.plus(retryAfter), props.maxAttemptsCeiling(), props.maxAttemptsCeiling(), bounded, now,
              lease.taskId()).update();
      outbox.publishTask(lease.taskId(), now);
    });
  }

  /** Expired leases become READY again (the attempt was counted at claim), or FAILED_TERMINAL with no budget left. */
  @Scheduled(fixedDelayString = "${smg.orchestration.recovery-interval:PT30S}")
  public int recoverExpiredLeases() {
    return inTx(now -> {
      int recovered = jdbc.sql(RECOVER_SQL).params(now, now).update();
      if (recovered > 0) {
        failOrphans(now);
        outbox.publishTasks(now, now);
      }
      return recovered;
    });
  }

  /** Next claimable task id, or null; a test seam (the result may be stale, so the claim UPDATE re-checks it). */
  Long candidate(OffsetDateTime now) {
    return DataAccessUtils.singleResult(claimQuery.queryForList(CLAIM_SQL, Long.class, now));
  }

  /**
   * Fails PENDING dependents of a task that can no longer succeed, until stable (a failed dependent orphans its own
   * dependents): DEPENDENCY_CANCELLED below a cancelled task, DEPENDENCY_FAILED below a failed one. An operator
   * retry of the failed parent revives the second kind.
   */
  void failOrphans(OffsetDateTime now) {
    int changed;
    do {
      changed = orphans(JobService.DEPENDENCY_CANCELLED, "p.state = 'CANCELED' OR p.state = 'FAILED_TERMINAL' "
          + "AND p.last_error = '" + JobService.DEPENDENCY_CANCELLED + "'", now)
          + orphans(JobService.DEPENDENCY_FAILED, "p.state = 'FAILED_TERMINAL' AND (p.last_error IS NULL OR p.last_error <> '"
          + JobService.DEPENDENCY_CANCELLED + "')", now);
    } while (changed > 0);
  }

  private int orphans(String error, String parentCondition, OffsetDateTime now) {
    return jdbc.sql("UPDATE analysis_task SET state = 'FAILED_TERMINAL', last_error = ?, updated_at = ? "
            + "WHERE state = 'PENDING' AND EXISTS (SELECT 1 FROM task_dependency d JOIN analysis_task p "
            + "ON p.id = d.depends_on_id WHERE d.task_id = analysis_task.id AND (" + parentCondition + "))")
        .params(error, now).update();
  }

  private void advance(Lease lease, TaskState to) {
    inTxVoid(now -> {
      requireTransition(lease, lockHeld(lease, now).state(), to);
      jdbc.sql("UPDATE analysis_task SET state = ?, updated_at = ? WHERE id = ?")
          .params(to.name(), now, lease.taskId()).update();
      outbox.publishTask(lease.taskId(), now);
    });
  }

  private Held lockHeld(Lease lease, OffsetDateTime now) {
    Held held = jdbc.sql("SELECT state, lease_owner, attempt_count, max_attempts, lease_until "
            + "FROM analysis_task WHERE id = ? FOR UPDATE").param(lease.taskId())
        .query((rs, n) -> new Held(TaskState.valueOf(rs.getString(1)), rs.getString(2), rs.getInt(3), rs.getInt(4),
            rs.getObject(5, OffsetDateTime.class)))
        .single();
    if (!lease.workerId().equals(held.owner()) || lease.attempt() != held.attempt() || !held.until().isAfter(now)) {
      throw new LeaseLostException(lease);
    }
    return held;
  }

  private static void requireTransition(Lease lease, TaskState from, TaskState to) {
    if (!from.canMoveTo(to)) {
      throw new IllegalStateException("task " + lease.taskId() + ": " + from + " -> " + to + " is not allowed");
    }
  }

  static String jsonObject(String json) {
    if (json.length() > MAX_JSON_CHARS) {
      throw new IllegalArgumentException("JSON longer than " + MAX_JSON_CHARS + " chars");
    }
    JsonNode node;
    try {
      node = JSON.readTree(json);
    } catch (JacksonException e) {
      throw new IllegalArgumentException("invalid JSON", e);
    }
    if (!node.isObject()) {
      throw new IllegalArgumentException("JSON must be an object");
    }
    return json;
  }

  private void inTxVoid(Consumer<OffsetDateTime> work) {
    tx.executeWithoutResult(status -> work.accept(now()));
  }

  private <T> T inTx(Function<OffsetDateTime, T> work) {
    return tx.execute(status -> work.apply(now()));
  }

  // Columns hold microseconds; truncating keeps Java-side expiry checks identical to what the database stores.
  private OffsetDateTime now() {
    return OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
  }
}
