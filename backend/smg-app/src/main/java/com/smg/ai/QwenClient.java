package com.smg.ai;

import com.smg.ai.QwenException.Kind;
import com.smg.ai.QwenService.ChatResult;
import com.smg.ai.QwenService.Message;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * OpenAI-compatible Qwen calls (contracts/qwen, ASSUMED until T02b). Redirects are never followed (threat row 24), so
 * a 3xx is an error; JDK hostname verification stays on. Bodies are never put in exceptions or logs. Every call
 * opens its own HTTP/1.1 connection and closes it before returning (T51): the server allows only 2 connections, so an
 * idle pooled connection must never outlive the slot that allowed it.
 */
final class QwenClient {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
  private static final int MAX_ERROR_BYTES = 64 * 1024;

  private final QwenProperties props;
  private final String apiKey;
  private final SSLContext ssl;

  QwenClient(QwenProperties props, String apiKey) {
    this.props = props;
    this.apiKey = apiKey;
    this.ssl = sslContext(props);
  }

  /** Truststore (internal CA) or JDK default trust; keystore = optional mTLS client certificate. */
  static SSLContext sslContext(QwenProperties p) {
    try {
      TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      tmf.init(p.truststore() == null ? null : p.truststore().load());
      KeyManager[] keys = null;
      if (p.keystore() != null) {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(p.keystore().load(), p.keystore().password().toCharArray());
        keys = kmf.getKeyManagers();
      }
      SSLContext ctx = SSLContext.getInstance("TLS");
      ctx.init(keys, tmf.getTrustManagers(), null);
      return ctx;
    } catch (GeneralSecurityException | IOException e) {
      throw new IllegalStateException("smg.ai.qwen: cannot load the TLS truststore/keystore", e);
    }
  }

  /** Non-streaming JSON-mode completion. finish_reason=length is TRUNCATED (never parsed, not retried blindly). */
  ChatResult chat(List<Message> messages, String requestId) {
    Map<String, Object> body = Map.of("model", props.model(), "messages", messages, "temperature", 0,
        "max_tokens", props.maxOutputTokens(), "stream", false, "response_format", Map.of("type", "json_object"));
    JsonNode r = send(request("/v1/chat/completions", requestId).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build());
    JsonNode choice = r.path("choices").path(0);
    String finish = choice.path("finish_reason").stringValue(null);
    if ("length".equals(finish)) {
      throw new QwenException(Kind.TRUNCATED, 200);
    }
    String content = choice.path("message").path("content").stringValue(null);
    if (!"stop".equals(finish) || content == null) {
      throw new QwenException(Kind.INVALID_RESPONSE, 200);
    }
    JsonNode usage = r.path("usage");
    return new ChatResult(content, r.path("id").stringValue(null), tokens(usage.path("prompt_tokens")),
        tokens(usage.path("completion_tokens")));
  }

  List<String> models(String requestId) {
    return send(request("/v1/models", requestId).GET().build()).path("data").valueStream()
        .map(m -> m.path("id").stringValue(null)).filter(Objects::nonNull).toList();
  }

  private static Integer tokens(JsonNode n) {
    return n.isInt() && n.intValue() >= 0 ? n.intValue() : null;
  }

  private HttpRequest.Builder request(String path, String requestId) {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(props.baseUrl() + path))
        .timeout(props.requestTimeout()).header("Accept", "application/json").header("X-Request-Id", requestId);
    if (!apiKey.isBlank()) {
      b.header("Authorization", "Bearer " + apiKey);
    }
    return b;
  }

  /** The error body is only inspected for the word "context" (context length exceeded); it is never kept. */
  private static boolean namesContext(InputStream body) throws IOException {
    return new String(body.readNBytes(MAX_ERROR_BYTES), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT)
        .contains("context");
  }

  /** 3xx → REDIRECT; 408/429/5xx/timeout/I/O → retryable; other non-200 (400, 401, ...) and TLS failures → not. */
  private JsonNode send(HttpRequest request) {
    // close() waits for the exchange and closes the connection; HTTP/1.1 so HTTP/2 never multiplexes or adds streams
    try (HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(props.connectTimeout()).followRedirects(HttpClient.Redirect.NEVER).sslContext(ssl).build()) {
      HttpResponse<InputStream> res = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
      try (InputStream body = res.body()) {
        int s = res.statusCode();
        if (s != 200) {
          throw new QwenException(s / 100 == 3 ? Kind.REDIRECT
              : s == 408 || s == 429 || s >= 500 ? Kind.HTTP_RETRYABLE
              : s == 400 && namesContext(body) ? Kind.CONTEXT_LENGTH : Kind.REJECTED, s);
        }
        return JSON.readTree(body.readNBytes(MAX_BODY_BYTES));
      }
    } catch (HttpTimeoutException e) {
      throw new QwenException(Kind.TIMEOUT, 0);
    } catch (SSLException e) {
      throw new QwenException(Kind.TLS, 0);
    } catch (IOException e) {
      throw new QwenException(Kind.IO_ERROR, 0);
    } catch (JacksonException e) {
      throw new QwenException(Kind.INVALID_RESPONSE, 200);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new QwenException(Kind.INTERRUPTED, 0);
    }
  }
}
