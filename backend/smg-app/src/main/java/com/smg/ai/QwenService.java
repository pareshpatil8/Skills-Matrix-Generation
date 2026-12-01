package com.smg.ai;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.DoubleSupplier;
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

  private final QwenProperties props;
  private final QwenClient client;
  private final SlotLeases slots;
  private final CircuitBreaker breaker;
  private final AttemptLog log;
  private final Clock clock;
  private final Sleeper sleeper;
  private final DoubleSupplier jitter;
  private volatile Long lastLatencyMs;

  public QwenService(QwenProperties props, String apiKey, DataSource ds, PlatformTransactionManager txManager) {
    this(props, apiKey, ds, txManager, Clock.systemUTC(), Sleeper.REAL, Math::random);
  }

  QwenService(QwenProperties props, String apiKey, DataSource ds, PlatformTransactionManager txManager, Clock clock,
      Sleeper sleeper, DoubleSupplier jitter) {
    this.props = props;
    this.client = new QwenClient(props, apiKey);
    this.slots = new SlotLeases(ds, txManager, clock, props.slotLease(), props.slotWait(), sleeper);
    this.breaker = new CircuitBreaker(props.breakerFailureThreshold(), props.breakerOpenDuration(), clock);
    this.log = new AttemptLog(JdbcClient.create(ds), clock);
    this.clock = clock;
    this.sleeper = sleeper;
    this.jitter = jitter;
  }

  /** Runs one completion for {@code taskId}; non-retryable failures and the last retryable one are rethrown. */
  public ChatResult chat(long taskId, long modelConfigId, List<Message> messages) {
    String requestId = AttemptLog.requestId();
    for (int attempt = 1; ; attempt++) {
      breaker.check();
      SlotLeases.Slot slot = slots.acquire();
      Instant start = clock.instant();
      try (slot) {
        ChatResult r = client.chat(messages, requestId);
        breaker.success();
        record(taskId, modelConfigId, "SUCCEEDED", r.promptTokens(), r.completionTokens(), start, null, requestId);
        return r;
      } catch (QwenException e) {
        if (e.kind().retryable()) {
          breaker.failure();
        }
        record(taskId, modelConfigId, e.kind().attemptStatus(), null, null, start, e.getMessage(), requestId);
        if (!e.kind().retryable() || attempt >= props.retryMaxAttempts()) {
          throw e;
        }
      }
      sleeper.sleep(backoff(props.retryBackoffInitial(), props.retryBackoffMax(), attempt, jitter.getAsDouble()));
    }
  }

  /** Served model ids (one try, same breaker and slot rules). */
  public List<String> models() {
    breaker.check();
    SlotLeases.Slot slot = slots.acquire();
    try (slot) {
      List<String> ids = client.models(AttemptLog.requestId());
      breaker.success();
      return ids;
    } catch (QwenException e) {
      if (e.kind().retryable()) {
        breaker.failure();
      }
      throw e;
    }
  }

  /** Id of the model_config_version row for the configured model and the caller's prompt/schema versions. */
  public long modelConfigId(String promptVersion, String schemaVersion) {
    return log.modelConfigId(props.model(), props.baseUrl(), props.plaintext(), promptVersion, schemaVersion);
  }

  public Health health() {
    return new Health(props.plaintext() ? "HTTP (plaintext)" : "HTTPS", breaker.state().name(), slots.inUse(),
        lastLatencyMs);
  }

  /** Delay after failed attempt n (1-based): min(max, initial * 2^(n-1)) scaled by a jitter factor in [0.5, 1). */
  static Duration backoff(Duration initial, Duration max, int attempt, double random) {
    long base = Math.min(max.toMillis(), initial.toMillis() << Math.min(attempt - 1, 20));
    return Duration.ofMillis((long) (base * (0.5 + random / 2)));
  }

  private void record(long taskId, long modelConfigId, String status, Integer promptTokens, Integer completionTokens,
      Instant start, String failure, String requestId) {
    lastLatencyMs = log.record("PRIMARY", taskId, modelConfigId, status, promptTokens, completionTokens, start, failure,
        requestId).latencyMs();
  }

  /** Whether the breaker would let a call through (closed, or open period over). Used to decide fallback recovery. */
  public boolean available() {
    return !breaker.isOpen();
  }
}
