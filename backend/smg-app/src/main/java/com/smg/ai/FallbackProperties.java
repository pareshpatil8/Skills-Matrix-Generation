package com.smg.ai;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Local CPU fallback (CR-02, D-02): an OpenAI-compatible server such as llama.cpp or Ollama. {@code authority} decides
 * what its answers may be used for; TRIAGE_ONLY (default) can never produce a competency claim. Plain http:// is
 * accepted only for a loopback host; any other host needs https://.
 */
@ConfigurationProperties("smg.ai.fallback")
public record FallbackProperties(
    String baseUrl,
    String model,
    @DefaultValue("TRIAGE_ONLY") Authority authority,
    @DefaultValue("PT5S") Duration connectTimeout,
    @DefaultValue("PT5M") Duration requestTimeout,
    @DefaultValue("256") int maxOutputTokens,
    @DefaultValue("1") int maxConcurrency,
    @DefaultValue("PT1M") Duration concurrencyWait,
    @DefaultValue("PT1M") Duration deferFor,
    @DefaultValue("16384") int contextWindowTokens) {

  /** Window of a small local triage model: input plus output tokens. */
  public static final int DEFAULT_CONTEXT_WINDOW = 16_384;

  public enum Authority { TRIAGE_ONLY, SEMANTIC_QUALIFIED }

  static final String PLAINTEXT_REFUSED = "smg.ai.fallback.base-url uses plaintext http:// for a non-loopback host; "
      + "use https:// or a localhost fallback server";

  public FallbackProperties {
    URI uri = URI.create(baseUrl);
    String scheme = uri.getScheme();
    if (uri.getHost() == null || uri.getUserInfo() != null || !("https".equals(scheme) || "http".equals(scheme))) {
      throw new IllegalArgumentException(
          "smg.ai.fallback.base-url must be http(s)://host[:port][/path] without credentials");
    }
    if ("http".equals(scheme) && !loopback(uri.getHost())) {
      throw new IllegalStateException(PLAINTEXT_REFUSED);
    }
    if (model == null || model.isBlank() || maxOutputTokens < 1 || maxConcurrency < 1 || !connectTimeout.isPositive()
        || !requestTimeout.isPositive() || concurrencyWait.isNegative() || !deferFor.isPositive()
        || QwenProperties.inputBudget(contextWindowTokens, maxOutputTokens, QwenProperties.DEFAULT_CONTEXT_MARGIN) < 1) {
      throw new IllegalArgumentException("smg.ai.fallback: need model, max-output-tokens and max-concurrency >= 1, "
          + "positive timeouts and defer-for, concurrency-wait >= 0, max-output-tokens plus a 5% margin inside context-window-tokens");
    }
    baseUrl = baseUrl.replaceAll("/+$", "");
  }

  private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(?:\\.\\d{1,3}){3}"); // URI has validated the ranges

  /** localhost, or a literal loopback IP; a host name is never resolved. */
  private static boolean loopback(String host) {
    if (host.equals("localhost")) {
      return true;
    }
    boolean v6 = host.startsWith("[");
    String literal = v6 ? host.substring(1, host.length() - 1) : host;
    if (!v6 && !IPV4.matcher(literal).matches()) {
      return false;
    }
    try {
      return InetAddress.getByName(literal).isLoopbackAddress(); // a literal: no DNS lookup
    } catch (UnknownHostException e) {
      return false;
    }
  }

  /** Input tokens one request may use, with the same safety margin as the primary. */
  public int inputBudget() {
    return QwenProperties.inputBudget(contextWindowTokens, maxOutputTokens, QwenProperties.DEFAULT_CONTEXT_MARGIN);
  }

  boolean plaintext() {
    return baseUrl.startsWith("http:");
  }

  /** Transport settings for the shared client: one attempt, default JDK trust (loopback http is allowed above). */
  QwenProperties transport() {
    return new QwenProperties(baseUrl, model, plaintext(), connectTimeout, requestTimeout, maxOutputTokens, 1,
        Duration.ofSeconds(1), Duration.ofSeconds(1), 1, Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ZERO,
        1, null, Duration.ofSeconds(1), null, null, contextWindowTokens, QwenProperties.DEFAULT_CONTEXT_MARGIN);
  }
}
