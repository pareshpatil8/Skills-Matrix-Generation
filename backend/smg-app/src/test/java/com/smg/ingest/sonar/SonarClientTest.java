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

  @Test
  void resultCapDefaultsToSonarsTenThousand() {
    var ctor = SonarCollector.class.getDeclaredConstructors()[0];
    var value = ctor.getParameters()[4].getAnnotation(org.springframework.beans.factory.annotation.Value.class);
    assertThat(value.value()).isEqualTo("${smg.sonar.result-cap:10000}");
  }
}
