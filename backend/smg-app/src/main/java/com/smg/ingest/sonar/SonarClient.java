package com.smg.ingest.sonar;

import com.smg.ingest.sonar.SonarException.Category;
import com.smg.source.SourceAccess.Access;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Read-only SonarQube GET. Redirects are never followed, so the token cannot be moved to another host (threat row 24).
 * A 429 is retried like the GitLab client: Retry-After seconds when given, else exponential backoff, both capped.
 */
@Component
class SonarClient {
  /** Waits on rate limits; replaceable in tests. */
  interface Sleeper {
    void sleep(Duration d) throws InterruptedException;
  }

  static final int MAX_ATTEMPTS = 5;
  static final long BACKOFF_SECONDS = 2;
  static final long MAX_WAIT_SECONDS = 120;
  private static final int MAX_BODY_BYTES = 16 * 1024 * 1024;

  private final Duration timeout;
  private final HttpClient client;
  private final Sleeper sleeper;

  @Autowired
  SonarClient(@Value("${smg.sources.timeout:10s}") Duration timeout) {
    this(timeout, Thread::sleep);
  }

  SonarClient(Duration timeout, Sleeper sleeper) {
    this.timeout = timeout;
    this.client = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
    this.sleeper = sleeper;
  }

  /** {@code query} must already be URL-encoded. Anything but 200 is an exception carrying a category. */
  String get(Access access, String path, String query) {
    String auth = "Basic " + Base64.getEncoder().encodeToString((access.secret() + ":").getBytes(StandardCharsets.UTF_8));
    HttpRequest request = HttpRequest.newBuilder(URI.create(access.baseUrl() + path + "?" + query)).timeout(timeout)
        .header("Authorization", auth).header("Accept", "application/json, text/plain").GET().build();
    try {
      for (int attempt = 1; ; attempt++) {
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try {
          return read(response);
        } catch (SonarException e) {
          if (e.category() != Category.RATE_LIMITED || attempt == MAX_ATTEMPTS) {
            throw e;
          }
        }
        String after = response.headers().firstValue("Retry-After").orElse("");
        long seconds = after.matches("\\d{1,6}") ? Long.parseLong(after) : BACKOFF_SECONDS << (attempt - 1);
        sleeper.sleep(Duration.ofSeconds(Math.min(seconds, MAX_WAIT_SECONDS)));
      }
    } catch (HttpTimeoutException e) {
      throw new SonarException(Category.TIMEOUT);
    } catch (IOException e) {
      throw new SonarException(Category.UNREACHABLE);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new SonarException(Category.UNREACHABLE);
    }
  }

  private static String read(HttpResponse<InputStream> response) throws IOException {
    try (InputStream body = response.body()) {
      int s = response.statusCode();
      if (s != 200) {
        throw new SonarException(s == 401 || s == 403 ? Category.AUTH : s == 404 ? Category.NOT_FOUND
            : s == 429 ? Category.RATE_LIMITED : Category.HTTP_ERROR);
      }
      return new String(body.readNBytes(MAX_BODY_BYTES), StandardCharsets.UTF_8);
    }
  }
}
