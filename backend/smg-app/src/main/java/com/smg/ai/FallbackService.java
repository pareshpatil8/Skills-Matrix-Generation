package com.smg.ai;

import com.smg.ai.FallbackProperties.Authority;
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

  /** One applied configuration: in-flight calls finish on the engine they started with. */
  private record Engine(AiConfigResolver.Snapshot snap, QwenClient client, Semaphore permits) {}

  private final AiConfigResolver config;
  private final String apiKey;
  private final AttemptLog log;
  private final FallbackRecheck rechecks;
  private final Clock clock;
  private Engine engine;

  FallbackService(FallbackProperties props, String apiKey, JdbcClient jdbc, Clock clock,
      FallbackQualifications qualifications, FallbackRecheck rechecks) {
    this(props, AiConfigResolver.fixed(null, null, props), apiKey, jdbc, clock, qualifications, rechecks);
  }

  /** Fails startup when SEMANTIC_QUALIFIED is configured for a model without a stored qualification record. */
  FallbackService(FallbackProperties props, AiConfigResolver config, String apiKey, JdbcClient jdbc, Clock clock,
      FallbackQualifications qualifications, FallbackRecheck rechecks) {
    requireQualified(props, qualifications);
    this.config = config;
    this.apiKey = apiKey;
    this.log = new AttemptLog(jdbc, clock);
    this.rechecks = rechecks;
    this.clock = clock;
  }

  /** The same rule at startup and when a saved version is applied. */
  static void requireQualified(FallbackProperties props, FallbackQualifications qualifications) {
    if (props.authority() == Authority.SEMANTIC_QUALIFIED && !qualifications.isQualified(props.model())) {
      throw new IllegalStateException("smg.ai.fallback.authority=SEMANTIC_QUALIFIED needs a fallback_qualification "
          + "record for model '" + props.model() + "'; run the benchmark and record the qualification first");
    }
  }

  private synchronized Engine engine() {
    AiConfigResolver.Snapshot s = config.current();
    if (engine == null || engine.snap() != s) {
      engine = new Engine(s, new QwenClient(s.fallback().transport(), apiKey), new Semaphore(s.fallback().maxConcurrency()));
    }
    return engine;
  }

  public Authority authority() {
    return engine().snap().fallback().authority();
  }

  public long modelConfigId(String promptVersion, String schemaVersion) {
    FallbackProperties props = engine().snap().fallback();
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
    Authority authority = authority();
    if (authority != Authority.SEMANTIC_QUALIFIED) {
      throw new IllegalStateException("fallback authority is " + authority + ": semantic work is not allowed");
    }
    return attempt(taskId, modelConfigId, messages, Function.identity()).value();
  }

  private <T> Done<T> attempt(long taskId, long modelConfigId, List<Message> messages,
      Function<ChatResult, T> parse) {
    Engine e = engine();
    String requestId = AttemptLog.requestId();
    Permits.acquire(e.permits(), e.snap().fallback().concurrencyWait());
    Instant start = clock.instant();
    try {
      ChatResult r = e.client().chat(messages, requestId);
      T value = parse.apply(r);
      long id = log.record("FALLBACK", taskId, modelConfigId, "SUCCEEDED", r.promptTokens(), r.completionTokens(),
          start, null, requestId).id();
      return new Done<>(value, id);
    } catch (QwenException ex) {
      log.record("FALLBACK", taskId, modelConfigId, ex.kind().attemptStatus(), null, null, start, ex.getMessage(),
          requestId);
      throw ex;
    } finally {
      e.permits().release();
    }
  }
}
