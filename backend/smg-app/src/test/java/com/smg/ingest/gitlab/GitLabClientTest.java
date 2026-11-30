package com.smg.ingest.gitlab;

import static com.smg.ingest.gitlab.GitLabStub.TOKEN;
import static com.smg.ingest.gitlab.GitLabStub.fixture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.ingest.gitlab.GitLabException.Kind;
import com.smg.ingest.gitlab.GitLabStub.Reply;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import tools.jackson.databind.JsonNode;

class GitLabClientTest {
  final GitLabStub stub = stub();
  final List<Duration> sleeps = new ArrayList<>();
  final GitLabClient client = new GitLabClient(stub.base(), TOKEN, Duration.ofSeconds(5), sleeps::add);

  static GitLabStub stub() {
    try {
      return new GitLabStub();
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  @AfterEach
  void stop() {
    stub.close();
  }

  static void fails(ThrowingCallable call, Kind kind, int status) {
    assertThatThrownBy(call).isInstanceOfSatisfying(GitLabException.class, e -> {
      assertThat(e.kind).isEqualTo(kind);
      assertThat(e.status).isEqualTo(status);
      assertThat(e).hasMessage(kind + " " + status);
    });
  }

  @Test
  void offsetPaginationFollowsXNextPageAndSendsTheTokenAsHeader() {
    stub.on("/items",
        new Reply(200, Map.of("X-Next-Page", "2"), "[{\"id\":1}]"),
        new Reply(200, Map.of("X-Next-Page", "3"), "[{\"id\":2}]"),
        new Reply(200, Map.of("X-Next-Page", ""), "[{\"id\":3}]"));
    List<JsonNode> all = client.all("/items?per_page=1");
    assertThat(all).extracting(n -> n.get("id").asInt()).containsExactly(1, 2, 3);
    assertThat(stub.calls("/items")).containsExactly("/api/v4/items?per_page=1", "/api/v4/items?per_page=1&page=2",
        "/api/v4/items?per_page=1&page=3");
    assertThat(stub.tokens).containsOnly(TOKEN);
  }

  @Test
  void keysetPaginationFollowsTheNextLink() {
    String next = stub.api() + "/projects?pagination=keyset&id_after=4";
    stub.on("/projects",
        new Reply(200, Map.of("Link", "<" + stub.api() + "/projects?p=0>; rel=\"prev\", <" + next + ">; rel=\"next\""),
            "[{\"id\":4}]"),
        new Reply(200, Map.of(), "[]"));
    GitLabClient.Page first = client.page("/projects?pagination=keyset");
    assertThat(first.next()).isEqualTo(next);
    GitLabClient.Page second = client.page(first.next());
    assertThat(second.items()).isEmpty();
    assertThat(second.next()).isNull();
  }

  @Test
  void nextLinksMustStayOnTheInstanceApi() {
    fails(() -> client.page("http://evil.example/api/v4/projects"), Kind.BAD_RESPONSE, 0);
    fails(() -> client.page(stub.base() + "/api/v4projects"), Kind.BAD_RESPONSE, 0);
    fails(() -> client.page(stub.api() + "/projects?x=a b"), Kind.BAD_RESPONSE, 0);
    assertThat(stub.requests).isEmpty();
  }

  @Test
  void malformedListsAreBadResponses() {
    stub.ok("/obj", "{\"id\":1}").ok("/broken", "[{").on("/odd", new Reply(200, Map.of("X-Next-Page", "2;x"), "[]"));
    fails(() -> client.page("/obj?a=1"), Kind.BAD_RESPONSE, 200);
    fails(() -> client.get("/broken"), Kind.BAD_RESPONSE, 200);
    fails(() -> client.page("/odd?a=1"), Kind.BAD_RESPONSE, 200);
  }

  @Test
  void getReturnsOneDocument() {
    stub.ok("/version", fixture("version.json"));
    assertThat(client.get("/version").get("version").asString()).isNotBlank();
  }

  @Test
  void retryAfterIsHonouredThenTheCallSucceeds() {
    stub.on("/items", new Reply(429, Map.of("Retry-After", "30"), "Retry later\n"), new Reply(200, Map.of(), "[]"));
    assertThat(client.page("/items?a=1").items()).isEmpty();
    assertThat(sleeps).containsExactly(Duration.ofSeconds(30));
  }

  @Test
  void withoutRetryAfterTheBackoffDoublesAndIsCapped() {
    stub.on("/items", new Reply(429, Map.of(), ""), new Reply(429, Map.of("Retry-After", "Wed, 21 Oct 2015 07:28:00 GMT"), ""),
        new Reply(429, Map.of("Retry-After", "999999"), ""), new Reply(200, Map.of(), "[]"));
    client.page("/items?a=1");
    assertThat(sleeps).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(120));
  }

  @Test
  void persistentRateLimitGivesUpAfterMaxAttemptsAsRetryable() {
    stub.on("/items", new Reply(429, Map.of("Retry-After", "1"), ""));
    fails(() -> client.page("/items?a=1"), Kind.RATE_LIMITED, 429);
    assertThat(stub.calls("/items")).hasSize(GitLabClient.MAX_ATTEMPTS);
    assertThat(sleeps).hasSize(GitLabClient.MAX_ATTEMPTS - 1);
    assertThat(new GitLabException(Kind.RATE_LIMITED, 429).retryable()).isTrue();
  }

  @Test
  void lowRateLimitRemainingSlowsDown() {
    stub.on("/items", new Reply(200, Map.of("RateLimit-Remaining", "6"), "[]"),
        new Reply(200, Map.of("RateLimit-Remaining", "x"), "[]"),
        new Reply(200, Map.of("RateLimit-Remaining", "5"), "[]"),
        new Reply(200, Map.of(), "[]"));
    for (int i = 0; i < 4; i++) {
      client.page("/items?a=1");
    }
    assertThat(sleeps).containsExactly(GitLabClient.SLOWDOWN);
  }

  @Test
  void httpStatusesMapToKinds() {
    stub.on("/s401", new Reply(401, Map.of(), "")).on("/s403", new Reply(403, Map.of(), ""))
        .on("/s302", new Reply(302, Map.of("Location", "https://elsewhere.example/"), ""))
        .on("/s500", new Reply(500, Map.of(), "")).on("/s400", new Reply(400, Map.of(), ""));
    fails(() -> client.get("/s401"), Kind.AUTH, 401);
    fails(() -> client.get("/s403"), Kind.FORBIDDEN, 403);
    fails(() -> client.get("/missing"), Kind.NOT_FOUND, 404);
    fails(() -> client.get("/s302"), Kind.REDIRECT, 302);
    fails(() -> client.get("/s500"), Kind.HTTP_ERROR, 500);
    fails(() -> client.get("/s400"), Kind.HTTP_ERROR, 400);
    assertThat(stub.calls("/s302")).hasSize(1);
  }

  @Test
  void retryableAndDeniedClassification() {
    assertThat(new GitLabException(Kind.HTTP_ERROR, 500).retryable()).isTrue();
    assertThat(new GitLabException(Kind.HTTP_ERROR, 499).retryable()).isFalse();
    assertThat(new GitLabException(Kind.TIMEOUT, 0).retryable()).isTrue();
    assertThat(new GitLabException(Kind.FORBIDDEN, 403).retryable()).isFalse();
    assertThat(new GitLabException(Kind.FORBIDDEN, 403).denied()).isTrue();
    assertThat(new GitLabException(Kind.NOT_FOUND, 404).denied()).isTrue();
    assertThat(new GitLabException(Kind.AUTH, 401).denied()).isFalse();
  }

  @Test
  void transportFailures() throws Exception {
    stub.on("/slow", new Reply(200, Map.of(), "{}", () -> sleep(1500)));
    GitLabClient quick = new GitLabClient(stub.base(), TOKEN, Duration.ofMillis(300), sleeps::add);
    fails(() -> quick.get("/slow"), Kind.TIMEOUT, 0);
    GitLabClient tls = new GitLabClient(stub.base().replace("http:", "https:"), TOKEN, Duration.ofSeconds(5), sleeps::add);
    fails(() -> tls.get("/version"), Kind.TLS_ERROR, 0);
    GitLabStub dead = new GitLabStub();
    dead.close();
    fails(() -> new GitLabClient(dead.base(), TOKEN, Duration.ofSeconds(5), sleeps::add).get("/x"), Kind.UNREACHABLE, 0);
  }

  @Test
  void interruptsKeepTheFlag() {
    stub.on("/items", new Reply(429, Map.of(), ""));
    GitLabClient interrupted = new GitLabClient(stub.base(), TOKEN, Duration.ofSeconds(5), d -> {
      throw new InterruptedException();
    });
    try {
      fails(() -> interrupted.get("/items"), Kind.INTERRUPTED, 0);
      assertThat(Thread.interrupted()).isTrue();
      Thread.currentThread().interrupt();
      fails(() -> client.get("/items"), Kind.INTERRUPTED, 0);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void fieldValidation() {
    JsonNode n = GitLabStub.json("{\"id\":4,\"sha\":\"abc\",\"blank\":\" \",\"num\":1.5,\"t\":\"2017-04-29T08:46:00Z\","
        + "\"bad\":\"yesterday\"}");
    assertThat(GitLabClient.id(n, "id")).isEqualTo(4);
    assertThat(GitLabClient.text(n, "sha")).isEqualTo("abc");
    assertThat(GitLabClient.time(n, "t")).isEqualTo(OffsetDateTime.parse("2017-04-29T08:46:00Z"));
    fails(() -> GitLabClient.id(n, "num"), Kind.BAD_RESPONSE, 200);
    fails(() -> GitLabClient.id(n, "sha"), Kind.BAD_RESPONSE, 200);
    fails(() -> GitLabClient.text(n, "id"), Kind.BAD_RESPONSE, 200);
    fails(() -> GitLabClient.text(n, "blank"), Kind.BAD_RESPONSE, 200);
    fails(() -> GitLabClient.text(n, "absent"), Kind.BAD_RESPONSE, 200);
    fails(() -> GitLabClient.time(n, "bad"), Kind.BAD_RESPONSE, 200);
  }

  static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
