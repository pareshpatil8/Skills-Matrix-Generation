package com.smg.ingest.sonar;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/** JDK HttpServer standing in for SonarQube, serving contracts/sonarqube fixtures; issues can come from a generated dataset. */
final class SonarStub implements AutoCloseable {
  static final Path CONTRACTS = Path.of("../../contracts/sonarqube");
  static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ");
  private static final AtomicInteger SEQ = new AtomicInteger();

  record Issue(String key, OffsetDateTime created, OffsetDateTime updated) {}

  final HttpServer server;
  final String prefix = "/s" + SEQ.incrementAndGet();
  final Map<String, Integer> status = new ConcurrentHashMap<>();
  final Map<String, String> body = new ConcurrentHashMap<>();
  final Map<String, String> auth = new ConcurrentHashMap<>();
  final List<String> requests = new CopyOnWriteArrayList<>();
  volatile List<Issue> dataset;

  SonarStub(String webservices) throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    body.put("/api/server/version", fixture("server-version.txt"));
    body.put("/api/webservices/list", fixture(webservices));
    body.put("/api/measures/component", fixture("measures-component.json"));
    body.put("/api/issues/search", fixture("issues-search.json"));
    body.put("/api/project_branches/list", fixture("project-branches-list.json"));
    body.put("/api/project_pull_requests/list", fixture("project-pull-requests-list.json"));
    body.put("/api/project_analyses/search", fixture("project-analyses-search.json"));
    server.createContext("/", this::handle);
    server.start();
  }

  static String fixture(String name) throws IOException {
    return Files.readString(CONTRACTS.resolve(name));
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + prefix;
  }

  long count(String path) {
    return requests.stream().filter(r -> r.startsWith(path)).count();
  }

  @Override
  public void close() {
    server.stop(0);
  }

  private void handle(HttpExchange ex) throws IOException {
    String path = ex.getRequestURI().getPath().substring(prefix.length());
    requests.add(path);
    auth.put(path, String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
    int code = status.getOrDefault(path, 200);
    String payload = code != 200 ? "{}" : dataset != null && path.equals("/api/issues/search") ? issues(ex) : body.get(path);
    if (code == 302) {
      ex.getResponseHeaders().add("Location", "http://elsewhere.invalid/");
    }
    byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
    ex.sendResponseHeaders(code, code == 302 ? -1 : bytes.length);
    if (code != 302) {
      ex.getResponseBody().write(bytes);
    }
    ex.close();
  }

  private String issues(HttpExchange ex) {
    Map<String, String> q = new HashMap<>();
    for (String kv : ex.getRequestURI().getRawQuery().split("&")) {
      String[] p = kv.split("=", 2);
      q.put(p[0], URLDecoder.decode(p[1], StandardCharsets.UTF_8));
    }
    OffsetDateTime lo = OffsetDateTime.parse(q.get("createdAfter"), TIME);
    OffsetDateTime hi = OffsetDateTime.parse(q.get("createdBefore"), TIME);
    List<Issue> hits = dataset.stream().filter(i -> !i.created().isBefore(lo) && !i.created().isAfter(hi))
        .sorted(Comparator.comparing(Issue::updated).reversed().thenComparing(Issue::key)).toList();
    int ps = Integer.parseInt(q.get("ps"));
    int p = Integer.parseInt(q.get("p"));
    List<String> page = new ArrayList<>();
    for (Issue i : hits.subList(Math.min((p - 1) * ps, hits.size()), Math.min(p * ps, hits.size()))) {
      page.add("{\"key\":\"" + i.key() + "\",\"author\":\"dev@example.com\",\"creationDate\":\"" + TIME.format(i.created())
          + "\",\"updateDate\":\"" + TIME.format(i.updated()) + "\"}");
    }
    return "{\"paging\":{\"pageIndex\":" + p + ",\"pageSize\":" + ps + ",\"total\":" + hits.size() + "},\"issues\":["
        + page.stream().collect(Collectors.joining(",")) + "]}";
  }
}
