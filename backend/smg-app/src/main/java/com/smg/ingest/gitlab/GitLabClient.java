package com.smg.ingest.gitlab;

import com.smg.ingest.gitlab.GitLabException.Kind;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * GitLab REST v4 reader (capability-matrix "Pagination", "Rate limiting"). The token travels in a header only and is
 * never logged. Redirects are never followed and next-page links must stay under the endpoint's API base, so the token
 * cannot be sent to another scheme or host (T06 policy, threat row 24).
 */
class GitLabClient {
  record Page(List<JsonNode> items, String next) {}

  /** Waits on rate limits; replaceable in tests. */
  interface Sleeper {
    Sleeper REAL = Thread::sleep;

    void sleep(Duration d) throws InterruptedException;
  }

  static final int MAX_ATTEMPTS = 5;
  static final long BACKOFF_SECONDS = 2;
  static final long MAX_WAIT_SECONDS = 120;
  static final int LOW_REMAINING = 5;
  static final Duration SLOWDOWN = Duration.ofSeconds(1);

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final int MAX_BODY_BYTES = 32 * 1024 * 1024;
  private static final Pattern NEXT = Pattern.compile("<([^>]+)>;\\s*rel=\"next\"");

  private record Response(int status, HttpHeaders headers, String body) {}

  private final HttpClient http;
  private final String base;
  private final String api;
  private final String token;
  private final Duration timeout;
  private final Sleeper sleeper;

  /** {@code baseUrl} must already have passed the source URL policy. */
  GitLabClient(String baseUrl, String token, Duration timeout, Sleeper sleeper) {
    this.http = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
    this.base = baseUrl;
    this.api = baseUrl + "/api/v4";
    this.token = token;
    this.timeout = timeout;
    this.sleeper = sleeper;
  }

  /** Git remote of a project on the same instance; the token goes to git through its environment, never the URL. */
  String remote(String pathWithNamespace) {
    return base + "/" + pathWithNamespace + ".git";
  }

  String token() {
    return token;
  }

  /** One JSON document; {@code path} is relative to the API base, e.g. {@code /projects/1}. */
  JsonNode get(String path) {
    return json(send(api + path).body());
  }

  /** One page of a list: a path relative to the API base, or a {@link Page#next()} link. */
  Page page(String pathOrLink) {
    String url = pathOrLink.startsWith("/") ? api + pathOrLink : pathOrLink;
    if (!url.startsWith(api + "/")) {
      throw new GitLabException(Kind.BAD_RESPONSE, 0); // a next link pointing off the instance
    }
    Response r = send(url);
    JsonNode body = json(r.body());
    if (!body.isArray()) {
      throw new GitLabException(Kind.BAD_RESPONSE, r.status());
    }
    List<JsonNode> items = new ArrayList<>();
    body.forEach(items::add);
    return new Page(items, next(url, r.headers()));
  }

  /** Every page of a list. */
  List<JsonNode> all(String path) {
    List<JsonNode> items = new ArrayList<>();
    for (String next = path; next != null; ) {
      Page p = page(next);
      items.addAll(p.items());
      next = p.next();
    }
    return items;
  }

  /** Keyset {@code Link rel="next"} when present, else offset {@code X-Next-Page}; first-page URLs always carry a query. */
  private static String next(String url, HttpHeaders headers) {
    Matcher link = NEXT.matcher(headers.firstValue("Link").orElse(""));
    if (link.find()) {
      return link.group(1);
    }
    String page = headers.firstValue("X-Next-Page").orElse("");
    if (page.isEmpty()) {
      return null;
    }
    if (!page.matches("\\d{1,9}")) {
      throw new GitLabException(Kind.BAD_RESPONSE, 200);
    }
    return url.replaceFirst("&page=\\d+", "") + "&page=" + page;
  }

  private Response send(String url) {
    for (int attempt = 1; ; attempt++) {
      Response r = exchange(url);
      if (r.status() == 429 && attempt < MAX_ATTEMPTS) {
        pause(retryAfter(r.headers(), attempt));
      } else if (r.status() == 200) {
        if (r.headers().firstValue("RateLimit-Remaining").filter(v -> v.matches("\\d{1,9}"))
            .map(Integer::parseInt).orElse(Integer.MAX_VALUE) <= LOW_REMAINING) {
          pause(SLOWDOWN); // nearly throttled: spread the next calls out instead of hitting 429
        }
        return r;
      } else {
        throw new GitLabException(kindOf(r.status()), r.status());
      }
    }
  }

  /** {@code Retry-After} in seconds when given, else exponential backoff; both capped. */
  private static Duration retryAfter(HttpHeaders headers, int attempt) {
    String value = headers.firstValue("Retry-After").orElse("");
    long seconds = value.matches("\\d{1,6}") ? Long.parseLong(value) : BACKOFF_SECONDS << (attempt - 1);
    return Duration.ofSeconds(Math.min(seconds, MAX_WAIT_SECONDS));
  }

  private static Kind kindOf(int status) {
    return switch (status) {
      case 401 -> Kind.AUTH;
      case 403 -> Kind.FORBIDDEN;
      case 404 -> Kind.NOT_FOUND;
      case 429 -> Kind.RATE_LIMITED;
      default -> status / 100 == 3 ? Kind.REDIRECT : Kind.HTTP_ERROR;
    };
  }

  private void pause(Duration d) {
    try {
      sleeper.sleep(d);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new GitLabException(Kind.INTERRUPTED, 0);
    }
  }

  private Response exchange(String url) {
    try {
      HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(timeout).header("PRIVATE-TOKEN", token)
          .header("Accept", "application/json").GET().build();
      HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
      try (InputStream body = response.body()) {
        return new Response(response.statusCode(), response.headers(),
            new String(body.readNBytes(MAX_BODY_BYTES), StandardCharsets.UTF_8));
      }
    } catch (IllegalArgumentException e) {
      throw new GitLabException(Kind.BAD_RESPONSE, 0); // malformed next link
    } catch (HttpTimeoutException e) {
      throw new GitLabException(Kind.TIMEOUT, 0);
    } catch (SSLException e) {
      throw new GitLabException(Kind.TLS_ERROR, 0);
    } catch (IOException e) {
      throw new GitLabException(Kind.UNREACHABLE, 0);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new GitLabException(Kind.INTERRUPTED, 0);
    }
  }

  private static JsonNode json(String body) {
    try {
      return JSON.readTree(body);
    } catch (JacksonException e) {
      throw new GitLabException(Kind.BAD_RESPONSE, 200);
    }
  }

  static long id(JsonNode node, String field) {
    JsonNode v = node.path(field);
    if (!v.isIntegralNumber()) {
      throw new GitLabException(Kind.BAD_RESPONSE, 200);
    }
    return v.asLong();
  }

  static String text(JsonNode node, String field) {
    JsonNode v = node.path(field);
    if (!v.isString() || v.asString().isBlank()) {
      throw new GitLabException(Kind.BAD_RESPONSE, 200);
    }
    return v.asString();
  }

  static OffsetDateTime time(JsonNode node, String field) {
    try {
      return OffsetDateTime.parse(text(node, field));
    } catch (DateTimeParseException e) {
      throw new GitLabException(Kind.BAD_RESPONSE, 200);
    }
  }
}
