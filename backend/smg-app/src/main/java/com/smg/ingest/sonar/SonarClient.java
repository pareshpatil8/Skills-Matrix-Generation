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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Read-only SonarQube GET. Redirects are never followed, so the token cannot be moved to another host (threat row 24). */
@Component
class SonarClient {
  private static final int MAX_BODY_BYTES = 16 * 1024 * 1024;

  private final Duration timeout;
  private final HttpClient client;

  SonarClient(@Value("${smg.sources.timeout:10s}") Duration timeout) {
    this.timeout = timeout;
    this.client = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
  }

  /** {@code query} must already be URL-encoded. Anything but 200 is an exception carrying a category. */
  String get(Access access, String path, String query) {
    String auth = "Basic " + Base64.getEncoder().encodeToString((access.secret() + ":").getBytes(StandardCharsets.UTF_8));
    HttpRequest request = HttpRequest.newBuilder(URI.create(access.baseUrl() + path + "?" + query)).timeout(timeout)
        .header("Authorization", auth).header("Accept", "application/json, text/plain").GET().build();
    try {
      HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
      try (InputStream body = response.body()) {
        int s = response.statusCode();
        if (s != 200) {
          throw new SonarException(s == 401 || s == 403 ? Category.AUTH : s == 404 ? Category.NOT_FOUND : Category.HTTP_ERROR);
        }
        return new String(body.readNBytes(MAX_BODY_BYTES), StandardCharsets.UTF_8);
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
}
