package com.smg.ai;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Primary Qwen adapter (DRD §7.2, §7.3, §27.2): breaker check, global slot, bounded retries with exponential backoff
 * and jitter, one task_attempt row per issued request. Throws {@link PrimaryUnavailable} while the breaker is open and
 * {@link QwenException} otherwise. Prompts and responses are never logged.
 */
public class QwenService {
  public record Message(String role, String content) {}

  /** Token counts are null when the server did not report them. */
  public record ChatResult(String content, String providerId, Integer promptTokens, Integer completionTokens) {}

  public record Health(String transport, String breaker, int slotsInUse, Long lastLatencyMs) {}

  /** One applied configuration: in-flight calls finish on the engine they started with. */
  private record Engine(AiConfigResolver.Snapshot snap, QwenClient client, CircuitBreaker breaker,
      Semaphore permits) {}

  private record Lease(SlotLeases.Slot slot, Semaphore permits, Duration coolDown) implements AutoCloseable {
    /** A timeout, I/O error or interrupt leaves the slot taken for the cool-down when it is closed. */
    <T> T run(Supplier<T> call) {
      try {
        return call.get();
      } catch (QwenException ex) {
        if (ex.kind() == QwenException.Kind.TIMEOUT || ex.kind() == QwenException.Kind.IO_ERROR
            || ex.kind() == QwenException.Kind.INTERRUPTED) {
          slot.coolDown(coolDown);
        }
        throw ex;
      }
    }

    @Override
    public void close() {
      slot.close();
      permits.release();
    }
  }

  private final AiConfigResolver config;
  private final SlotLeases slots;
  private final AttemptLog log;
  private final Clock clock;
  private final Sleeper sleeper;
  private final DoubleSupplier jitter;
  private volatile Long lastLatencyMs;
  private Engine engine;

  public QwenService(QwenProperties props, String apiKey, DataSource ds, PlatformTransactionManager txManager) {
    this(props, apiKey, ds, txManager, Clock.systemUTC(), Sleeper.REAL, Math::random);
  }

  QwenService(QwenProperties props, String apiKey, DataSource ds, PlatformTransactionManager txManager, Clock clock,
      Sleeper sleeper, DoubleSupplier jitter) {
    this(props, AiConfigResolver.fixed(props, apiKey, null), ds, txManager, clock, sleeper, jitter);
  }

  /** {@code props} fixes what no saved version changes: slot lease, wait and max-connections. */
  QwenService(QwenProperties props, AiConfigResolver config, DataSource ds, PlatformTransactionManager txManager,
      Clock clock, Sleeper sleeper, DoubleSupplier jitter) {
    this.config = config;
    this.slots = new SlotLeases(ds, txManager, clock, props.slotLease(), props.slotWait(), sleeper,
        props.maxConnections());
    this.log = new AttemptLog(JdbcClient.create(ds), clock);
    this.clock = clock;
    this.sleeper = sleeper;
    this.jitter = jitter;
  }

  /** Runs one completion for {@code taskId}; non-retryable failures and the last retryable one are rethrown. */
  public ChatResult chat(long taskId, long modelConfigId, List<Message> messages) {
    Engine e = engine();
    QwenProperties props = e.snap().primary();
    String requestId = AttemptLog.requestId();
    for (int attempt = 1; ; attempt++) {
      e.breaker().check();
      Lease lease = acquire(e);
      Instant start = clock.instant();
      try (lease) {
        ChatResult r = lease.run(() -> e.client().chat(messages, requestId));
        e.breaker().success();
        record(taskId, modelConfigId, "SUCCEEDED", r.promptTokens(), r.completionTokens(), start, null, requestId);
        return r;
      } catch (QwenException ex) {
        if (ex.kind().retryable()) {
          e.breaker().failure();
        }
        record(taskId, modelConfigId, ex.kind().attemptStatus(), null, null, start, ex.getMessage(), requestId);
        if (!ex.kind().retryable() || attempt >= props.retryMaxAttempts()) {
          throw ex;
        }
      }
      sleeper.sleep(backoff(props.retryBackoffInitial(), props.retryBackoffMax(), attempt, jitter.getAsDouble()));
    }
  }

  /** Served model ids (one try, same breaker and slot rules). */
  public List<String> models() {
    Engine e = engine();
    e.breaker().check();
    Lease lease = acquire(e);
    try (lease) {
      List<String> ids = lease.run(() -> e.client().models(AttemptLog.requestId()));
      e.breaker().success();
      return ids;
    } catch (QwenException ex) {
      if (ex.kind().retryable()) {
        e.breaker().failure();
      }
      throw ex;
    }
  }

  /** Id of the model_config_version row for the configured model and the caller's prompt/schema versions. */
  public long modelConfigId(String promptVersion, String schemaVersion) {
    QwenProperties props = engine().snap().primary();
    return log.modelConfigId(props.model(), props.baseUrl(), props.plaintext(), promptVersion, schemaVersion);
  }

  /** Input tokens one request may use under the effective configuration (window - output - margin). */
  public int inputBudgetTokens() {
    return engine().snap().primary().inputBudget();
  }

  /** Calls that may be in flight at once: the version's concurrency, never more than the global API slots. */
  public int concurrency() {
    AiConfigResolver.Snapshot s = engine().snap();
    return Math.min(s.concurrency(), s.primary().maxConnections());
  }

  public Health health() {
    Engine e = engine();
    return new Health(e.snap().primary().plaintext() ? "HTTP (plaintext)" : "HTTPS", e.breaker().state().name(),
        slots.inUse(), lastLatencyMs);
  }

  /** The engine for the effective configuration; a new version gets a fresh client and breaker. */
  private synchronized Engine engine() {
    AiConfigResolver.Snapshot s = config.current();
    if (engine == null || engine.snap() != s) {
      engine = new Engine(s, new QwenClient(s.primary(), s.apiKey()),
          new CircuitBreaker(s.primary().breakerFailureThreshold(), s.primary().breakerOpenDuration(), clock),
          new Semaphore(s.concurrency()));
    }
    return engine;
  }

  /** The version's own concurrency first, then the global slot (never more than max-connections). */
  private Lease acquire(Engine e) {
    Permits.acquire(e.permits(), e.snap().primary().slotWait());
    try {
      return new Lease(slots.acquire(), e.permits(), e.snap().primary().transportCooldown());
    } catch (RuntimeException ex) {
      e.permits().release();
      throw ex;
    }
  }

  /** Delay after failed attempt n (1-based): min(max, initial * 2^(n-1)) scaled by a jitter factor in [0.5, 1). */
  static Duration backoff(Duration initial, Duration max, int attempt, double random) {
    long base = Math.min(max.toMillis(), initial.toMillis() << Math.min(attempt - 1, 20));
    return Duration.ofMillis((long) (base * (0.5 + random / 2)));
  }

  /**
   * How long a task waits after its n-th consecutive deferral (1-based attempt): {@code first} doubled per attempt,
   * capped at defer-backoff-max. A retryable outage defers again and again; it never fails the task.
   */
  public Duration deferFor(Duration first, int attempt) {
    return backoff(first, engine().snap().primary().deferBackoffMax(), attempt, 1);
  }

  private void record(long taskId, long modelConfigId, String status, Integer promptTokens, Integer completionTokens,
      Instant start, String failure, String requestId) {
    lastLatencyMs = log.record("PRIMARY", taskId, modelConfigId, status, promptTokens, completionTokens, start, failure,
        requestId).latencyMs();
  }

  /** Whether the breaker would let a call through (closed, or open period over). Used to decide fallback recovery. */
  public boolean available() {
    return !engine().breaker().isOpen();
  }
}
