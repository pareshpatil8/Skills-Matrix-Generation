package com.smg.ai;

import com.smg.ai.FallbackProperties.Authority;
import com.smg.ai.QwenException.Kind;
import com.smg.ai.QwenService.ChatResult;
import com.smg.ai.QwenService.Message;
import com.smg.ai.TriageResult.Source;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Local CPU fallback adapter (CR-02; PR-F019). Same transport and error mapping as the primary, no global slots, its
 * own concurrency limit, no retries or breaker (a failure leaves the work waiting). Every issued request is a
 * task_attempt row with mode FALLBACK. Under TRIAGE_ONLY the only public result is {@link TriageResult}.
 */
public class FallbackService {
  private record Done<T>(T value, long attemptId) {}

  private final FallbackProperties props;
  private final QwenClient client;
  private final AttemptLog log;
  private final FallbackRecheck rechecks;
  private final Semaphore permits;
  private final Clock clock;

  /** Fails startup when SEMANTIC_QUALIFIED is configured for a model without a stored qualification record. */
  FallbackService(FallbackProperties props, String apiKey, JdbcClient jdbc, Clock clock,
      FallbackQualifications qualifications, FallbackRecheck rechecks) {
    if (props.authority() == Authority.SEMANTIC_QUALIFIED && !qualifications.isQualified(props.model())) {
      throw new IllegalStateException("smg.ai.fallback.authority=SEMANTIC_QUALIFIED needs a fallback_qualification "
          + "record for model '" + props.model() + "'; run the benchmark and record the qualification first");
    }
    this.props = props;
    this.client = new QwenClient(props.transport(), apiKey);
    this.log = new AttemptLog(jdbc, clock);
    this.rechecks = rechecks;
    this.permits = new Semaphore(props.maxConcurrency());
    this.clock = clock;
  }

  public Authority authority() {
    return props.authority();
  }

  public long modelConfigId(String promptVersion, String schemaVersion) {
    return log.modelConfigId(props.model(), props.baseUrl(), props.plaintext(), promptVersion, schemaVersion);
  }

  /** Classifies one item. A SKIP or LOW_VALUE verdict is flagged for a primary re-check after recovery. */
  public TriageResult triage(long taskId, long modelConfigId, String item) {
    Done<TriageVerdict> done = attempt(taskId, modelConfigId, Triage.prompt(item), r -> Triage.parse(r.content()));
    rechecks.flag(taskId, done.value(), done.attemptId());
    return new TriageResult(done.value(), Source.FALLBACK);
  }

  /** Free-form completion for semantic work. Refused unless the authority is SEMANTIC_QUALIFIED. */
  public ChatResult complete(long taskId, long modelConfigId, List<Message> messages) {
    if (props.authority() != Authority.SEMANTIC_QUALIFIED) {
      throw new IllegalStateException("fallback authority is " + props.authority() + ": semantic work is not allowed");
    }
    return attempt(taskId, modelConfigId, messages, Function.identity()).value();
  }

  private <T> Done<T> attempt(long taskId, long modelConfigId, List<Message> messages,
      Function<ChatResult, T> parse) {
    String requestId = AttemptLog.requestId();
    acquire();
    Instant start = clock.instant();
    try {
      ChatResult r = client.chat(messages, requestId);
      T value = parse.apply(r);
      long id = log.record("FALLBACK", taskId, modelConfigId, "SUCCEEDED", r.promptTokens(), r.completionTokens(),
          start, null, requestId).id();
      return new Done<>(value, id);
    } catch (QwenException e) {
      log.record("FALLBACK", taskId, modelConfigId, e.kind().attemptStatus(), null, null, start, e.getMessage(),
          requestId);
      throw e;
    } finally {
      permits.release();
    }
  }

  private void acquire() {
    try {
      if (!permits.tryAcquire(props.concurrencyWait().toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)) {
        throw new QwenException(Kind.NO_SLOT, 0);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new QwenException(Kind.INTERRUPTED, 0);
    }
  }
}
