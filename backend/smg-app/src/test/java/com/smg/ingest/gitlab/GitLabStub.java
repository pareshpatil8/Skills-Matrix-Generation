package com.smg.ingest.gitlab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** JDK HttpServer standing in for GitLab, serving contracts/gitlab fixtures. Unrouted paths answer 404. */
final class GitLabStub implements AutoCloseable {
  static final Path CONTRACTS = Path.of("../../contracts/gitlab");
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final String TOKEN = "glpat-SECRET-token";

  record Reply(int status, Map<String, String> headers, String body, Runnable before) {
    Reply(int status, Map<String, String> headers, String body) {
      this(status, headers, body, () -> { });
    }
  }

  final HttpServer server;
  final List<String> requests = Collections.synchronizedList(new ArrayList<>());
  final List<String> tokens = Collections.synchronizedList(new ArrayList<>());
  private final Map<String, Deque<Reply>> routes = new ConcurrentHashMap<>();

  GitLabStub() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", this::handle);
    ok("/version", fixture("version.json")); // a supported major unless a test says otherwise
    server.start();
  }

  String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  String api() {
    return base() + "/api/v4";
  }

  /** Replies in order; the last one repeats. {@code path} is below /api/v4 and matches any query. */
  GitLabStub on(String path, Reply... replies) {
    routes.put("/api/v4" + path, new ArrayDeque<>(List.of(replies)));
    return this;
  }

  GitLabStub ok(String path, String body) {
    return on(path, new Reply(200, Map.of(), body));
  }

  /** Requests (path?query) whose path is exactly {@code path} below /api/v4. */
  List<String> calls(String path) {
    synchronized (requests) {
      return requests.stream().filter(r -> r.equals("/api/v4" + path) || r.startsWith("/api/v4" + path + "?")).toList();
    }
  }

  private void handle(HttpExchange ex) throws IOException {
    String path = ex.getRequestURI().getRawPath();
    String query = ex.getRequestURI().getRawQuery();
    requests.add(query == null ? path : path + "?" + query);
    tokens.add(String.valueOf(ex.getRequestHeaders().getFirst("PRIVATE-TOKEN")));
    Deque<Reply> queue = routes.get(path);
    Reply reply;
    if (queue == null) {
      reply = new Reply(404, Map.of(), "{\"message\":\"404 Not Found\"}");
    } else {
      synchronized (queue) {
        reply = queue.size() > 1 ? queue.poll() : queue.peek();
      }
    }
    reply.before().run();
    reply.headers().forEach((k, v) -> ex.getResponseHeaders().add(k, v));
    byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
    ex.sendResponseHeaders(reply.status(), bytes.length == 0 ? -1 : bytes.length);
    if (bytes.length > 0) {
      ex.getResponseBody().write(bytes);
    }
    ex.close();
  }

  @Override
  public void close() {
    server.stop(0);
  }

  static String fixture(String name) {
    try {
      return Files.readString(CONTRACTS.resolve(name));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static JsonNode json(String text) {
    return JSON.readTree(text);
  }

  /** The first element of a list fixture, as a mutable object. */
  static ObjectNode first(String name) {
    return (ObjectNode) json(fixture(name)).get(0);
  }

  static String array(JsonNode... items) {
    ArrayNode a = JSON.createArrayNode();
    for (JsonNode i : items) {
      a.add(i);
    }
    return a.toString();
  }
}
