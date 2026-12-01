package com.smg.ingest.sonar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.ingest.sonar.SonarException.Category;
import com.smg.source.SourceAccess.Access;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** Transport failures are categories only: no URL, token or body text. */
class SonarClientTest {
  final SonarClient client = new SonarClient(Duration.ofMillis(400));

  static Category category(Runnable r) {
    try {
      r.run();
      return null;
    } catch (SonarException e) {
      return e.category();
    }
  }

  @Test
  void slowServerTimesOut() throws Exception {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.createContext("/", ex -> {
      try {
        Thread.sleep(3000);
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
      }
      ex.close();
    });
    s.start();
    try {
      assertThat(category(() -> client.get(new Access(1, "http://127.0.0.1:" + s.getAddress().getPort(), "t"), "/x", "")))
          .isEqualTo(Category.TIMEOUT);
    } finally {
      s.stop(0);
    }
  }

  @Test
  void unauthorizedAndForbiddenAreBothAuth() throws Exception {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.createContext("/a", ex -> ex.sendResponseHeaders(401, -1));
    s.createContext("/b", ex -> ex.sendResponseHeaders(403, -1));
    s.start();
    try {
      Access a = new Access(1, "http://127.0.0.1:" + s.getAddress().getPort(), "t");
      assertThat(category(() -> client.get(a, "/a", ""))).isEqualTo(Category.AUTH);
      assertThat(category(() -> client.get(a, "/b", ""))).isEqualTo(Category.AUTH);
    } finally {
      s.stop(0);
    }
  }

  @Test
  void closedPortIsUnreachable() throws Exception {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.start();
    String url = "http://127.0.0.1:" + s.getAddress().getPort();
    s.stop(0);
    assertThat(category(() -> client.get(new Access(1, url, "t"), "/x", ""))).isEqualTo(Category.UNREACHABLE);
  }

  @Test
  void interruptedThreadKeepsItsFlag() throws Exception {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.createContext("/", ex -> ex.sendResponseHeaders(200, -1));
    s.start();
    Thread.currentThread().interrupt();
    try {
      assertThat(category(() -> client.get(new Access(1, "http://127.0.0.1:" + s.getAddress().getPort(), "t"), "/x", "")))
          .isEqualTo(Category.UNREACHABLE);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
      s.stop(0);
    }
  }

  @Test
  void exceptionCarriesOnlyItsCategory() {
    SonarException e = new SonarException(Category.AUTH);
    assertThat(e).hasMessage("AUTH").hasNoCause();
    assertThat(e.unavailable()).isTrue();
    assertThat(new SonarException(Category.NOT_FOUND).unavailable()).isTrue();
    assertThat(new SonarException(Category.HTTP_ERROR).unavailable()).isFalse();
    assertThatThrownBy(() -> SonarStore.digest("NOPE", "x")).isInstanceOf(IllegalStateException.class);
    assertThat(SonarStore.sha256("abc")).isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
  }

  /** Answers 429 {@code limited} times (with {@code retryAfter} when not null), then 200 "ok". */
  static HttpServer limited(int limited, String retryAfter) throws Exception {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    s.createContext("/", ex -> {
      if (calls.incrementAndGet() <= limited) {
        if (retryAfter != null) {
          ex.getResponseHeaders().add("Retry-After", retryAfter);
        }
        ex.sendResponseHeaders(429, -1);
      } else {
        ex.sendResponseHeaders(200, 2);
        ex.getResponseBody().write("ok".getBytes());
      }
      ex.close();
    });
    s.start();
    return s;
  }

  @Test
  void rateLimitIsRetriedWithCappedRetryAfterOrBackoff() throws Exception {
    java.util.List<Duration> waits = new java.util.ArrayList<>();
    SonarClient patient = new SonarClient(Duration.ofSeconds(5), waits::add);
    HttpServer s = limited(4, null);
    try {
      assertThat(patient.get(new Access(1, "http://127.0.0.1:" + s.getAddress().getPort(), "t"), "/x", "")).isEqualTo("ok");
      assertThat(waits).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(8),
          Duration.ofSeconds(16));
    } finally {
      s.stop(0);
    }
    waits.clear();
    s = limited(3, "999");
    HttpServer t = limited(1, "7");
    HttpServer u = limited(1, "soon");
    try {
      assertThat(patient.get(new Access(1, "http://127.0.0.1:" + s.getAddress().getPort(), "t"), "/x", "")).isEqualTo("ok");
      assertThat(patient.get(new Access(1, "http://127.0.0.1:" + t.getAddress().getPort(), "t"), "/x", "")).isEqualTo("ok");
      assertThat(patient.get(new Access(1, "http://127.0.0.1:" + u.getAddress().getPort(), "t"), "/x", "")).isEqualTo("ok");
      assertThat(waits).containsExactly(Duration.ofSeconds(120), Duration.ofSeconds(120), Duration.ofSeconds(120),
          Duration.ofSeconds(7), Duration.ofSeconds(2));
    } finally {
      s.stop(0);
      t.stop(0);
      u.stop(0);
    }
  }

  @Test
  void persistentRateLimitGivesUpAfterFiveAttempts() throws Exception {
    java.util.List<Duration> waits = new java.util.ArrayList<>();
    HttpServer s = limited(5, "1");
    try {
      Access a = new Access(1, "http://127.0.0.1:" + s.getAddress().getPort(), "t");
      assertThat(category(() -> new SonarClient(Duration.ofSeconds(5), waits::add).get(a, "/x", "")))
          .isEqualTo(Category.RATE_LIMITED);
      assertThat(waits).hasSize(4);
    } finally {
      s.stop(0);
    }
  }

  @Test
  void anInterruptedWaitIsUnreachableAndKeepsTheFlag() throws Exception {
    HttpServer s = limited(1, "1");
    try {
      Access a = new Access(1, "http://127.0.0.1:" + s.getAddress().getPort(), "t");
      assertThat(category(() -> new SonarClient(Duration.ofSeconds(5), d -> {
        throw new InterruptedException();
      }).get(a, "/x", ""))).isEqualTo(Category.UNREACHABLE);
      assertThat(Thread.interrupted()).isTrue();
    } finally {
      s.stop(0);
    }
  }
}
