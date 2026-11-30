package com.smg.source;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.net.ssl.SSLException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Connection probe (capability-matrix: GitLab /version + token self, SonarQube server version + webservices list).
 * Redirects are never followed, so a credentialed request cannot be moved to another scheme or host (threat row 24);
 * a 3xx is an error. Results carry a category only: no secret, URL or exception text is echoed.
 */
@Component
class SourceConnectionTester {
  enum Category { NO_CREDENTIAL, INVALID_URL, TIMEOUT, TLS_ERROR, UNREACHABLE, AUTH, REDIRECT, HTTP_ERROR, BAD_RESPONSE }

  record Result(boolean ok, String version, String edition, List<String> capabilities, Category error) {}

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final int MAX_BODY_BYTES = 8 * 1024 * 1024;
  private static final List<String> SONAR_NEEDED = List.of("api/components", "api/measures", "api/issues",
      "api/project_branches", "api/project_pull_requests");

  private static final class Failure extends RuntimeException {
    final transient Category category;

    Failure(Category category) {
      super(category.name(), null, false, false);
      this.category = category;
    }
  }

  private final SourceUrlPolicy policy;
  private final Duration timeout;
  private final HttpClient client;

  SourceConnectionTester(SourceUrlPolicy policy, @Value("${smg.sources.timeout:10s}") Duration timeout) {
    this.policy = policy;
    this.timeout = timeout;
    this.client = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
  }

  Result test(SourceService.Kind kind, String baseUrl, String secret) {
    try {
      if (secret == null) {
        throw new Failure(Category.NO_CREDENTIAL);
      }
      String base;
      try {
        base = policy.check(baseUrl); // re-checked: the allowlist or the http flag may have changed since it was saved
      } catch (ResponseStatusException e) {
        throw new Failure(Category.INVALID_URL);
      }
      return kind == SourceService.Kind.GITLAB ? gitlab(base, secret) : sonar(base, secret);
    } catch (Failure f) {
      return new Result(false, null, null, List.of(), f.category);
    }
  }

  private Result gitlab(String base, String token) {
    JsonNode v = json(get(base + "/api/v4/version", "PRIVATE-TOKEN", token));
    String version = text(v, "version");
    List<String> caps = new ArrayList<>(List.of("version"));
    try { // token self-inspection needs GitLab 15.5+; absence only means one capability fewer
      JsonNode self = json(get(base + "/api/v4/personal_access_tokens/self", "PRIVATE-TOKEN", token));
      caps.add("token-self");
      self.path("scopes").forEach(s -> caps.add("scope:" + s.asString()));
    } catch (Failure ignored) {
      // capability not available
    }
    return new Result(true, version, v.path("enterprise").asBoolean() ? "EE" : "CE", caps, null);
  }

  /** shortcut: edition is inferred from api/project_pull_requests (Developer+), as system/info needs admin; upgrade if exact editions are needed. */
  private Result sonar(String base, String token) {
    String auth = "Basic " + Base64.getEncoder().encodeToString((token + ":").getBytes(StandardCharsets.UTF_8));
    String version = get(base + "/api/server/version", "Authorization", auth).trim();
    JsonNode services = json(get(base + "/api/webservices/list", "Authorization", auth)).path("webServices");
    if (version.isEmpty() || !services.isArray()) {
      throw new Failure(Category.BAD_RESPONSE);
    }
    Set<String> paths = new HashSet<>();
    services.forEach(s -> paths.add(s.path("path").asString()));
    return new Result(true, version, paths.contains("api/project_pull_requests") ? "DEVELOPER_OR_HIGHER" : "COMMUNITY",
        SONAR_NEEDED.stream().filter(paths::contains).toList(), null);
  }

  private String get(String url, String authHeader, String authValue) {
    HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(timeout).header(authHeader, authValue)
        .header("Accept", "application/json, text/plain").GET().build();
    try {
      HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
      try (InputStream body = response.body()) {
        int s = response.statusCode();
        if (s != 200) {
          throw new Failure(s / 100 == 3 ? Category.REDIRECT : s == 401 || s == 403 ? Category.AUTH : Category.HTTP_ERROR);
        }
        return new String(body.readNBytes(MAX_BODY_BYTES), StandardCharsets.UTF_8);
      }
    } catch (HttpTimeoutException e) {
      throw new Failure(Category.TIMEOUT);
    } catch (SSLException e) { // handshake, certificate or protocol mismatch: an operator fix, not a network outage
      throw new Failure(Category.TLS_ERROR);
    } catch (IOException e) {
      throw new Failure(Category.UNREACHABLE);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new Failure(Category.UNREACHABLE);
    }
  }

  private static JsonNode json(String body) {
    try {
      return JSON.readTree(body);
    } catch (JacksonException e) {
      throw new Failure(Category.BAD_RESPONSE);
    }
  }

  private static String text(JsonNode node, String field) {
    JsonNode v = node.path(field);
    if (!v.isString()) {
      throw new Failure(Category.BAD_RESPONSE);
    }
    return v.asString();
  }
}
