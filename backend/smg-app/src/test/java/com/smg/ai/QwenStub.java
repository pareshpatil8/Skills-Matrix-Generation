package com.smg.ai;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** JDK HttpServer serving contracts/qwen fixtures; counts requests and concurrent in-flight requests. */
public final class QwenStub implements AutoCloseable {
  public record Reply(int status, String body, long delayMs, String location) {
    public Reply delayed(long ms) {
      return new Reply(status, body, ms, location);
    }
  }

  static final Path QWEN = Path.of("../../contracts/qwen");
  static final JsonMapper JSON = JsonMapper.builder().build();

  final HttpServer server;
  final Deque<Reply> replies = new ConcurrentLinkedDeque<>();
  public final AtomicInteger requests = new AtomicInteger();
  final AtomicInteger inFlight = new AtomicInteger();
  public final AtomicInteger maxInFlight = new AtomicInteger();
  final List<Headers> headers = Collections.synchronizedList(new java.util.ArrayList<>());
  final List<String> bodies = Collections.synchronizedList(new java.util.ArrayList<>());
  final List<String> paths = Collections.synchronizedList(new java.util.ArrayList<>());

  private QwenStub(HttpServer server, Reply... replies) {
    this.server = server;
    this.replies.addAll(List.of(replies));
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", this::handle);
    server.start();
  }

  public static QwenStub http(Reply... replies) throws IOException {
    return new QwenStub(HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0), replies);
  }

  /** HTTPS with the given server context; {@code needClientAuth} for mTLS. */
  static QwenStub https(SSLContext ctx, boolean needClientAuth, Reply... replies) throws IOException {
    HttpsServer s = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.setHttpsConfigurator(new HttpsConfigurator(ctx) {
      @Override
      public void configure(HttpsParameters params) {
        SSLParameters p = ctx.getDefaultSSLParameters();
        p.setNeedClientAuth(needClientAuth);
        params.setSSLParameters(p);
      }
    });
    return new QwenStub(s, replies);
  }

  /** A contracts/qwen file: error fixtures carry http_status + body, the rest are 200 bodies. */
  public static Reply fixture(String name) {
    try {
      String text = Files.readString(QWEN.resolve(name));
      JsonNode node = JSON.readTree(text);
      return node.has("http_status") ? new Reply(node.get("http_status").asInt(), node.get("body").toString(), 0, null)
          : new Reply(200, text, 0, null);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public static Reply ok() {
    return fixture("chat-response.json");
  }

  static Reply body(int status, String body) {
    return new Reply(status, body, 0, null);
  }

  static Reply redirect(String location) {
    return new Reply(302, "", 0, location);
  }

  public String url() {
    return (server instanceof HttpsServer ? "https" : "http") + "://127.0.0.1:" + server.getAddress().getPort();
  }

  private void handle(HttpExchange ex) throws IOException {
    requests.incrementAndGet();
    maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
    paths.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath());
    headers.add(ex.getRequestHeaders());
    bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    Reply r;
    synchronized (replies) { // check-then-poll must be atomic: concurrent requests could otherwise drain the last reply
      r = replies.size() > 1 ? replies.poll() : replies.peek();
    }
    try {
      Thread.sleep(r.delayMs());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    inFlight.decrementAndGet(); // before replying: the client may release its slot as soon as it has the response
    if (r.location() != null) {
      ex.getResponseHeaders().add("Location", r.location());
    }
    byte[] bytes = r.body().getBytes(StandardCharsets.UTF_8);
    ex.sendResponseHeaders(r.status(), bytes.length == 0 ? -1 : bytes.length);
    if (bytes.length > 0) {
      ex.getResponseBody().write(bytes);
    }
    ex.close();
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
