package com.smg.ai;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Qwen transport (D-06). The base-url scheme picks the transport; http:// needs {@code allow-plaintext-http=true} or
 * startup fails. The API key is not here: it comes from {@code smg.ai.qwen.api-key} or env {@code SMG_QWEN_API_KEY}.
 */
@ConfigurationProperties("smg.ai.qwen")
public record QwenProperties(
    String baseUrl,
    String model,
    @DefaultValue("false") boolean allowPlaintextHttp,
    @DefaultValue("PT10S") Duration connectTimeout,
    @DefaultValue("PT2M") Duration requestTimeout,
    @DefaultValue("2048") int maxOutputTokens,
    @DefaultValue("3") int retryMaxAttempts,
    @DefaultValue("PT1S") Duration retryBackoffInitial,
    @DefaultValue("PT30S") Duration retryBackoffMax,
    @DefaultValue("5") int breakerFailureThreshold,
    @DefaultValue("PT30S") Duration breakerOpenDuration,
    @DefaultValue("PT1M") Duration slotLease,
    @DefaultValue("PT2M") Duration slotWait,
    @DefaultValue("2") int maxConnections,
    Duration slotCooldownAfterTransportError,
    @DefaultValue("PT10M") Duration deferBackoffMax,
    Store truststore,
    Store keystore,
    @DefaultValue("235000") int contextWindowTokens,
    @DefaultValue("0.05") double contextSafetyMargin) {

  /** Context window and safety margin (fraction of the window) of the packaged Qwen model: input plus output tokens. */
  public static final int DEFAULT_CONTEXT_WINDOW = 235_000;
  public static final double DEFAULT_CONTEXT_MARGIN = 0.05;

  static final String PLAINTEXT_REFUSED = "smg.ai.qwen.base-url uses plaintext http:// but "
      + "smg.ai.qwen.allow-plaintext-http is not true. Use https://, or set the flag only under the D-06 risk exception.";

  public QwenProperties {
    URI uri = URI.create(baseUrl);
    String scheme = uri.getScheme();
    if (uri.getHost() == null || uri.getUserInfo() != null || !("https".equals(scheme) || "http".equals(scheme))) {
      throw new IllegalArgumentException("smg.ai.qwen.base-url must be http(s)://host[:port][/path] without credentials");
    }
    if ("http".equals(scheme) && !allowPlaintextHttp) {
      throw new IllegalStateException(PLAINTEXT_REFUSED);
    }
    if (model == null || model.isBlank() || maxOutputTokens < 1 || retryMaxAttempts < 1 || breakerFailureThreshold < 1
        || !connectTimeout.isPositive() || !requestTimeout.isPositive() || !retryBackoffInitial.isPositive()
        || retryBackoffMax.compareTo(retryBackoffInitial) < 0 || !breakerOpenDuration.isPositive()
        || slotLease.compareTo(Duration.ofSeconds(1)) < 0 || slotWait.isNegative() || maxConnections < 1
        || slotCooldownAfterTransportError != null && slotCooldownAfterTransportError.isNegative()
        || !deferBackoffMax.isPositive()) {
      throw new IllegalArgumentException("smg.ai.qwen: need model, max-output-tokens/retry-max-attempts/"
          + "breaker-failure-threshold >= 1, positive timeouts and backoff-initial <= backoff-max, "
          + "breaker-open-duration > 0, slot-lease >= 1s, slot-wait >= 0, max-connections >= 1, "
          + "slot-cooldown-after-transport-error >= 0, defer-backoff-max > 0");
    }
    if (!(contextSafetyMargin >= 0) || inputBudget(contextWindowTokens, maxOutputTokens, contextSafetyMargin) < 1) {
      throw new IllegalArgumentException("smg.ai.qwen: context-safety-margin must be >= 0 and "
          + "max-output-tokens + margin must leave room for input inside context-window-tokens");
    }
    baseUrl = baseUrl.replaceAll("/+$", "");
  }

  /** Input tokens one request may use: the window minus the reserved output minus the safety margin (rounded up). */
  public static int inputBudget(int window, int maxOutputTokens, double margin) {
    return window - maxOutputTokens - (int) Math.ceil(window * margin);
  }

  public int inputBudget() {
    return inputBudget(contextWindowTokens, maxOutputTokens, contextSafetyMargin);
  }

  /** How long a slot stays taken after a timeout or I/O error: the server may still count that connection. */
  Duration transportCooldown() {
    return slotCooldownAfterTransportError == null ? requestTimeout : slotCooldownAfterTransportError;
  }

  boolean plaintext() {
    return baseUrl.startsWith("http:");
  }

  /** A PKCS12 (default) or JKS file. toString never shows the password. */
  public record Store(Path path, String password, @DefaultValue("PKCS12") String type) {
    public Store {
      if (path == null || password == null) {
        throw new IllegalArgumentException("smg.ai.qwen truststore/keystore need both path and password");
      }
    }

    KeyStore load() throws GeneralSecurityException, IOException {
      KeyStore ks = KeyStore.getInstance(type);
      try (InputStream in = Files.newInputStream(path)) {
        ks.load(in, password.toCharArray());
      }
      return ks;
    }

    @Override
    public String toString() {
      return "Store[path=" + path + ", type=" + type + "]";
    }
  }
}
