package com.smg.source;

import static org.assertj.core.api.Assertions.assertThat;

import com.smg.source.SourceConnectionTester.Category;
import com.smg.source.SourceConnectionTester.Result;
import com.smg.source.SourceService.Kind;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Probes run against a JDK HttpServer stub serving the contracts/ fixtures. */
class SourceConnectionTesterTest {
  static final Path CONTRACTS = Path.of("../../contracts");
  static final String SECRET = "tok-SECRET-123";
  static final String UNVERIFIED = "token scopes could not be verified";
  
  final List<HttpServer> servers = new java.util.ArrayList<>();
  final Map<String, String> authSeen = new ConcurrentHashMap<>();
  final SourceConnectionTester tester = new SourceConnectionTester(SourceUrlPolicyTest.plain(), Duration.ofSeconds(5));

  @AfterEach
  void stop() {
    servers.forEach(s -> s.stop(0));
  }

  static String fixture(String name) throws IOException {
    return Files.readString(CONTRACTS.resolve(name));
  }

  HttpServer server() throws IOException {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.start();
    servers.add(s);
    return s;
  }

  String url(HttpServer s) {
    return "http://127.0.0.1:" + s.getAddress().getPort();
  }

  void route(HttpServer s, String path, int status, String body) {
    s.createContext(path, ex -> {
      authSeen.put(path, String.valueOf(ex.getRequestHeaders().getFirst(path.contains("/v4/") ? "PRIVATE-TOKEN" : "Authorization")));
      reply(ex, status, body);
    });
  }

  static void reply(HttpExchange ex, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
    if (bytes.length > 0) {
      ex.getResponseBody().write(bytes);
    }
    ex.close();
  }

  HttpServer gitlab(int versionStatus, String version, int selfStatus, String self) throws IOException {
    HttpServer s = server();
    route(s, "/api/v4/version", versionStatus, version);
    route(s, "/api/v4/personal_access_tokens/self", selfStatus, self);
    return s;
  }

  HttpServer sonar(String version, String webservices) throws IOException {
    HttpServer s = server();
    route(s, "/api/server/version", 200, version);
    route(s, "/api/webservices/list", 200, webservices);
    return s;
  }

  Result gl(HttpServer s) {
    return tester.test(Kind.GITLAB, url(s), SECRET);
  }

  Result sq(HttpServer s) {
    return tester.test(Kind.SONARQUBE, url(s), SECRET);
  }

  void failed(Result r, Category c) {
    assertThat(r.ok()).isFalse();
    assertThat(r.error()).isEqualTo(c);
    assertThat(r.version()).isNull();
    assertThat(r.edition()).isNull();
    assertThat(r.capabilities()).isEmpty();
    assertThat(r.toString()).doesNotContain(SECRET);
  }

  @Test
  void gitlabEnterpriseWithTokenSelf() throws Exception {
    HttpServer s = gitlab(200, fixture("gitlab/version.json"), 200, fixture("gitlab/token-self.json"));
    Result r = gl(s);
    assertThat(r).isEqualTo(new Result(true, "18.1.1-ee", "EE", List.of("version", "token-self", "scope:read_api", "scope:read_repository"), null));
    assertThat(authSeen.get("/api/v4/version")).isEqualTo(SECRET);
    assertThat(authSeen.get("/api/v4/personal_access_tokens/self")).isEqualTo(SECRET);
    assertThat(r.toString()).doesNotContain(SECRET);
  }

  @Test
  void gitlabCommunityWithoutTokenSelfStillSucceeds() throws Exception {
    Result r = gl(gitlab(200, "{\"version\":\"17.0.0\",\"enterprise\":false}", 404, ""));
    assertThat(r).isEqualTo(new Result(true, "17.0.0", "CE", List.of("version"), null, UNVERIFIED));
    Result noFlag = gl(gitlab(200, "{\"version\":\"17.0.0\"}", 200, "not json"));
    assertThat(noFlag).isEqualTo(new Result(true, "17.0.0", "CE", List.of("version"), null, UNVERIFIED));
  }

  @Test
  void gitlabBadVersionResponses() throws Exception {
    failed(gl(gitlab(200, "{\"revision\":\"x\"}", 200, "{}")), Category.BAD_RESPONSE);
    failed(gl(gitlab(200, "{\"version\":17}", 200, "{}")), Category.BAD_RESPONSE);
    failed(gl(gitlab(200, "<html>", 200, "{}")), Category.BAD_RESPONSE);
  }

  @Test
  void oversizedBodyIsTruncatedAndRejected() throws Exception {
    String huge = "{" + " ".repeat(9 * 1024 * 1024) + "\"version\":\"1\"}";
    failed(gl(gitlab(200, huge, 200, "{}")), Category.BAD_RESPONSE);
  }

  @Test
  void sonarDeveloperEditionAndCapabilities() throws Exception {
    Result r = sq(sonar(fixture("sonarqube/server-version.txt"), fixture("sonarqube/webservices-list.developer.json")));
    assertThat(r).isEqualTo(new Result(true, "6.3.0.1234", "DEVELOPER_OR_HIGHER", List.of("api/components", "api/measures",
        "api/issues", "api/project_branches", "api/project_pull_requests"), null));
    String expected = "Basic " + java.util.Base64.getEncoder().encodeToString((SECRET + ":").getBytes(StandardCharsets.UTF_8));
    assertThat(authSeen.get("/api/server/version")).isEqualTo(expected);
    assertThat(authSeen.get("/api/webservices/list")).isEqualTo(expected);
  }

  @Test
  void sonarCommunityEdition() throws Exception {
    Result r = sq(sonar("10.6\n", fixture("sonarqube/webservices-list.community.json")));
    assertThat(r).isEqualTo(new Result(true, "10.6", "COMMUNITY",
        List.of("api/components", "api/measures", "api/issues", "api/project_branches"), null));
  }

  @Test
  void sonarBadResponses() throws Exception {
    failed(sq(sonar("  \n", fixture("sonarqube/webservices-list.json"))), Category.BAD_RESPONSE);
    failed(sq(sonar("10.6", "{\"webServices\":{}}")), Category.BAD_RESPONSE);
    failed(sq(sonar("10.6", "{}")), Category.BAD_RESPONSE);
    failed(sq(sonar("10.6", "nope")), Category.BAD_RESPONSE);
  }

  @Test
  void httpStatusesAreCategorised() throws Exception {
    failed(gl(gitlab(401, "x", 200, "{}")), Category.AUTH);
    failed(gl(gitlab(403, "x", 200, "{}")), Category.AUTH);
    failed(gl(gitlab(404, "x", 200, "{}")), Category.HTTP_ERROR);
    failed(gl(gitlab(500, "x", 200, "{}")), Category.HTTP_ERROR);
    failed(gl(gitlab(204, "", 200, "{}")), Category.HTTP_ERROR);
    failed(gl(gitlab(302, "", 200, "{}")), Category.REDIRECT);
  }

  @Test
  void redirectsAreNeverFollowed() throws Exception {
    AtomicInteger hits = new AtomicInteger();
    HttpServer target = server();
    target.createContext("/", ex -> {
      hits.incrementAndGet();
      reply(ex, 200, "{\"version\":\"1\"}");
    });
    HttpServer origin = server();
    origin.createContext("/", ex -> {
      ex.getResponseHeaders().add("Location", url(target) + "/api/v4/version");
      reply(ex, 302, "");
    });
    failed(gl(origin), Category.REDIRECT);
    assertThat(hits).hasValue(0);
  }

  @Test
  void slowServerTimesOut() throws Exception {
    HttpServer s = server();
    s.createContext("/", ex -> {
      try {
        Thread.sleep(3000);
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
      }
      ex.close();
    });
    SourceConnectionTester quick = new SourceConnectionTester(SourceUrlPolicyTest.plain(), Duration.ofMillis(300));
    failed(quick.test(Kind.GITLAB, url(s), SECRET), Category.TIMEOUT);
  }

  @Test
  void closedPortIsUnreachable() throws Exception {
    HttpServer s = server();
    String dead = url(s);
    s.stop(0);
    failed(tester.test(Kind.SONARQUBE, dead, SECRET), Category.UNREACHABLE);
  }

  @Test
  void tlsFailureIsNotReportedAsUnreachable() throws Exception {
    HttpServer s = gitlab(200, fixture("gitlab/version.json"), 200, "{}");
    failed(tester.test(Kind.GITLAB, url(s).replace("http:", "https:"), SECRET), Category.TLS_ERROR);
  }

  @Test
  void interruptedThreadKeepsItsFlag() throws Exception {
    HttpServer s = gitlab(200, fixture("gitlab/version.json"), 200, "{}");
    Thread.currentThread().interrupt();
    try {
      failed(gl(s), Category.UNREACHABLE);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void missingCredentialAndDisallowedUrlNeverReachTheNetwork() {
    failed(tester.test(Kind.GITLAB, "http://127.0.0.1:1", null), Category.NO_CREDENTIAL);
    SourceConnectionTester strict = new SourceConnectionTester(SourceUrlPolicyTest.strict(), Duration.ofSeconds(5));
    failed(strict.test(Kind.GITLAB, "http://127.0.0.1:1", SECRET), Category.INVALID_URL);
  }

  static String self(String... scopes) {
    return "{\"scopes\":[" + java.util.Arrays.stream(scopes).map(x -> "\"" + x + "\"").collect(java.util.stream.Collectors.joining(",")) + "]}";
  }

  @Test
  void everySupportedMajorPasses() throws Exception {
    for (int major = 16; major <= 19; major++) {
      Result r = gl(gitlab(200, fixture("gitlab/majors/" + major + "/version.json"), 200, fixture("gitlab/token-self.json")));
      assertThat(r.ok()).as("major " + major).isTrue();
      assertThat(r.detail()).isNull();
    }
  }

  @Test
  void aMajorBelowTheMinimumFailsWithAClearDetail() throws Exception {
    Result r = gl(gitlab(200, "{\"version\":\"15.11.13-ee\"}", 200, self("api")));
    failed(r, Category.VERSION_TOO_OLD);
    assertThat(r.detail()).isEqualTo("GitLab 16 or newer is required");
    SourceConnectionTester strict = new SourceConnectionTester(SourceUrlPolicyTest.plain(), Duration.ofSeconds(5), 17, 19);
    failed(strict.test(Kind.GITLAB, url(gitlab(200, "{\"version\":\"16.9.0\"}", 200, self("api"))), SECRET),
        Category.VERSION_TOO_OLD);
  }

  @Test
  void aMajorAboveTheTestedOneProceedsWithAWarning() throws Exception {
    Result r = gl(gitlab(200, "{\"version\":\"20.1.0\"}", 200, self("api")));
    assertThat(r.ok()).isTrue();
    assertThat(r.detail()).isEqualTo("GitLab is newer than the last tested major 19");
    SourceConnectionTester wide = new SourceConnectionTester(SourceUrlPolicyTest.plain(), Duration.ofSeconds(5), 16, 20);
    assertThat(wide.test(Kind.GITLAB, url(gitlab(200, "{\"version\":\"20.1.0\"}", 200, self("api"))), SECRET).detail()).isNull();
    Result both = gl(gitlab(200, "{\"version\":\"20.1.0\"}", 404, ""));
    assertThat(both.detail()).isEqualTo("GitLab is newer than the last tested major 19; " + UNVERIFIED);
  }

  @Test
  void anUnparseableVersionIsABadResponse() throws Exception {
    failed(gl(gitlab(200, "{\"version\":\"nightly\"}", 200, self("api"))), Category.BAD_RESPONSE);
  }

  @Test
  void aTokenNeedsReadApiAndReadRepositoryOrApi() throws Exception {
    String v = "{\"version\":\"18.0.0\"}";
    for (String[] ok : new String[][] {{"api"}, {"read_api", "read_repository"}, {"read_api", "write_repository"}}) {
      assertThat(gl(gitlab(200, v, 200, self(ok))).ok()).as(String.join(",", ok)).isTrue();
    }
    Result noRepo = gl(gitlab(200, v, 200, self("read_api")));
    failed(noRepo, Category.MISSING_SCOPE);
    assertThat(noRepo.detail()).isEqualTo("missing scope: read_repository");
    Result noApi = gl(gitlab(200, v, 200, self("read_repository")));
    failed(noApi, Category.MISSING_SCOPE);
    assertThat(noApi.detail()).isEqualTo("missing scope: read_api");
    Result none = gl(gitlab(200, v, 200, self("read_user")));
    assertThat(none.detail()).isEqualTo("missing scope: read_api, read_repository");
    assertThat(none.toString()).doesNotContain(SECRET);
    failed(gl(gitlab(200, v, 200, "{}")), Category.MISSING_SCOPE);
  }

  @Test
  void anInvertedVersionRangeIsRejected() {
    org.assertj.core.api.Assertions.assertThatThrownBy(
        () -> new SourceConnectionTester(SourceUrlPolicyTest.plain(), Duration.ofSeconds(5), 20, 19))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
