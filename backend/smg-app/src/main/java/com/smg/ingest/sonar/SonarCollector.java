package com.smg.ingest.sonar;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.FAILURE;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import com.smg.ingest.sonar.SonarException.Category;
import com.smg.ingest.sonar.SonarModel.Capability;
import com.smg.ingest.sonar.SonarModel.Coverage;
import com.smg.ingest.sonar.SonarModel.Evidence;
import com.smg.ingest.sonar.SonarModel.Item;
import com.smg.ingest.sonar.SonarModel.Snapshot;
import com.smg.source.SourceAccess;
import com.smg.source.SourceAccess.Access;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Capability negotiation (CR-05, PR-F060) and collection of measures, issues, branches, pull requests and analyses
 * (PR-F010, F021; an analysis revision links a fixed issue to its remediating commit, T41).
 * A capability the server does not offer is reported UNAVAILABLE and never invented. Each run writes versions, coverage and
 * the issue cursor in one transaction, so a failed run leaves the cursor where it was.
 */
@Service
class SonarCollector {
  static final int PAGE = 500;

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final DateTimeFormatter SONAR_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ");
  private static final OffsetDateTime EPOCH = OffsetDateTime.of(2000, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
  private static final String METRICS = "coverage,bugs,vulnerabilities,code_smells,duplicated_lines_density";
  private static final String PULL_REQUESTS_PATH = "api/project_pull_requests";
  private static final Map<String, String> WEB_SERVICES = Map.of("MEASURES", "api/measures", "ISSUES", "api/issues",
      "BRANCHES", "api/project_branches", "PULL_REQUESTS", PULL_REQUESTS_PATH, "ANALYSES", "api/project_analyses");

  private final SonarClient client;
  private final SourceAccess access;
  private final SonarStore store;
  private final AuditService audit;
  private final int cap;
  private final Duration overlap;
  private final Clock clock;

  /**
   * {@code cap}: result window of issues/search, 10,000 on SonarQube (ASM, verify in T02b); lowered only by tests.
   * {@code overlap}: issues are re-read this far below the stored mark, as Compute Engine lag or a backdated analysis
   * can write updates older than it (re-reads are idempotent by fingerprint).
   */
  SonarCollector(SonarClient client, SourceAccess access, SonarStore store, AuditService audit,
      @Value("${smg.sonar.result-cap:10000}") int cap, @Value("${smg.sonar.issue-overlap:PT1H}") Duration overlap,
      Clock clock) {
    this.cap = cap;
    this.overlap = overlap;
    this.clock = clock;
    this.client = client;
    this.access = access;
    this.store = store;
    this.audit = audit;
  }

  /** Detects version, edition and offered web services, persists the snapshot and returns it. */
  Snapshot negotiate(long endpointId, String actor) {
    try {
      Snapshot snapshot = negotiate(access.sonar(endpointId));
      store.saveSnapshot(endpointId, snapshot);
      audit.record(CONFIG, "SONAR_NEGOTIATED", SUCCESS, actor, "SOURCE", String.valueOf(endpointId), null);
      return snapshot;
    } catch (SonarException e) {
      throw failed("SONAR_NEGOTIATED", endpointId, actor, e);
    }
  }

  /**
   * A 404 on the linked project, or a 401/403 once the project was collected before, means the project was deleted
   * or access revoked (DRD §12): FAILED coverage and a MISSING link, never an UNAVAILABLE capability.
   */
  List<Coverage> collect(long endpointId, String projectKey, String actor) {
    Access a = access.sonar(endpointId);
    long link = store.linkId(endpointId, projectKey);
    boolean worked = store.collectedBefore(endpointId, projectKey);
    try {
      Snapshot snapshot = negotiate(a);
      store.saveSnapshot(endpointId, snapshot);
      Map<String, Capability> caps = snapshot.capabilities().stream()
          .collect(Collectors.toMap(Capability::capability, c -> c));
      String project = "project=" + enc(projectKey);
      store.persist(endpointId, projectKey, List.of(
          run("MEASURES", caps, worked, () -> measures(a, projectKey)),
          run("ISSUES", caps, worked, () -> issues(a, projectKey, store.cursor(endpointId, projectKey).orElse(null))),
          run("BRANCHES", caps, worked, () -> listing(a, "/api/project_branches/list", project, "branches", "BRANCHES",
              "SONAR_BRANCH", "name", "analysisDate", projectKey)),
          run("PULL_REQUESTS", caps, worked, () -> listing(a, "/api/project_pull_requests/list", project, "pullRequests",
              "PULL_REQUESTS", "SONAR_PR", "key", "analysisDate", projectKey)),
          // shortcut: the newest 500 analyses only (one page); an issue closed by an older one stays unattributed
          run("ANALYSES", caps, worked, () -> listing(a, "/api/project_analyses/search", project + "&ps=" + PAGE,
              "analyses", "ANALYSES", "SONAR_ANALYSIS", "key", "date", projectKey))));
      audit.record(CONFIG, "SONAR_COLLECTED", SUCCESS, actor, "SONAR_PROJECT", projectKey, null);
      return store.coverage(endpointId, projectKey);
    } catch (SonarException e) { // only negotiation failures get here: per-evidence failures become coverage rows
      if (worked && e.category() == Category.AUTH) { // a token that worked was revoked
        store.markMissing(link);
      }
      throw failed("SONAR_COLLECTED", endpointId, actor, e);
    }
  }

  private ResponseStatusException failed(String action, long endpointId, String actor, SonarException e) {
    audit.record(CONFIG, action, FAILURE, actor, "SOURCE", String.valueOf(endpointId), e.category().name());
    return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "SonarQube request failed: " + e.category());
  }

  /** shortcut: edition is inferred from api/project_pull_requests (Developer+), as system/info needs admin. */
  private Snapshot negotiate(Access a) {
    String version = client.get(a, "/api/server/version", "").trim();
    JsonNode services = json(client.get(a, "/api/webservices/list", "")).path("webServices");
    if (version.isEmpty() || version.length() > 64 || !services.isArray()) {
      throw new SonarException(Category.BAD_RESPONSE);
    }
    Set<String> paths = new HashSet<>();
    services.forEach(s -> paths.add(s.path("path").asString()));
    String edition = paths.contains(PULL_REQUESTS_PATH) ? "DEVELOPER_OR_HIGHER" : "COMMUNITY";
    List<Capability> caps = WEB_SERVICES.entrySet().stream().sorted(Map.Entry.comparingByKey())
        .map(e -> paths.contains(e.getValue()) ? new Capability(e.getKey(), "AVAILABLE", null)
            : new Capability(e.getKey(), "UNAVAILABLE", e.getValue() + " is not offered by this server (" + edition + ")"))
        .toList();
    return new Snapshot(version, edition, caps);
  }

  private static Evidence run(String name, Map<String, Capability> caps, boolean worked, Supplier<Evidence> body) {
    Capability c = caps.get(name);
    if (!c.status().equals("AVAILABLE")) {
      return new Evidence(name, "UNAVAILABLE", c.reason(), List.of(), null);
    }
    try {
      return body.get();
    } catch (SonarException e) {
      if (e.category() == Category.NOT_FOUND || worked && e.unavailable()) {
        return new Evidence(name, "FAILED", SonarStore.SOURCE_GONE + e.category().name(), List.of(), null);
      }
      return new Evidence(name, e.unavailable() ? "UNAVAILABLE" : "FAILED", e.category().name(), List.of(), null);
    }
  }

  private Evidence measures(Access a, String key) {
    JsonNode measures = json(client.get(a, "/api/measures/component", "component=" + enc(key) + "&metricKeys=" + METRICS))
        .path("component").path("measures");
    if (!measures.isArray()) {
      throw new SonarException(Category.BAD_RESPONSE);
    }
    return new Evidence("MEASURES", "AVAILABLE", null,
        List.of(new Item("SONAR_MEASURES", "measures:" + key, measures.toString(), OffsetDateTime.now(clock))), null);
  }

  private Evidence listing(Access a, String path, String query, String field, String evidence,
      String type, String idField, String timeField, String key) {
    JsonNode rows = json(client.get(a, path, query)).path(field);
    if (!rows.isArray()) {
      throw new SonarException(Category.BAD_RESPONSE);
    }
    List<Item> items = new ArrayList<>();
    for (JsonNode n : rows) {
      items.add(new Item(type, type.toLowerCase() + ":" + key + ":" + text(n, idField), n.toString(), time(n, timeField)));
    }
    return new Evidence(evidence, "AVAILABLE", null, items, null);
  }

  private Evidence issues(Access a, String key, String watermark) {
    Scan scan = new Scan(a, key, watermark == null ? null : OffsetDateTime.parse(watermark));
    scan.window(EPOCH, OffsetDateTime.now(clock.withZone(ZoneOffset.UTC)).plusDays(1).truncatedTo(ChronoUnit.SECONDS));
    // a truncated window is always a one-second leaf, so truncation implies more than one window
    String note = scan.windows == 1 ? null : "Sonar result cap of " + cap + ": " + scan.windows + " creation-date windows"
        + (scan.truncated ? ", at least one truncated; cursor not advanced" : "");
    String cursor = scan.truncated || scan.newest == null ? null : scan.newest.toString();
    return new Evidence("ISSUES", scan.truncated ? "PARTIAL" : "AVAILABLE", note, List.copyOf(scan.items.values()), cursor);
  }

  /** Issues newest-update first, partitioned by creation date whenever a window would exceed the result cap. */
  private final class Scan {
    final Access access;
    final String key;
    final OffsetDateTime mark;
    final Map<String, Item> items = new LinkedHashMap<>();
    int windows;
    boolean truncated;
    OffsetDateTime newest;

    /** The scan starts {@code overlap} below the stored mark; the new mark never moves below the old one. */
    Scan(Access access, String key, OffsetDateTime stored) {
      this.access = access;
      this.key = key;
      this.mark = stored == null ? null : stored.minus(overlap);
      this.newest = stored;
    }

    void window(OffsetDateTime lo, OffsetDateTime hi) {
      JsonNode first = page(lo, hi, 1);
      JsonNode total = first.path("paging").path("total");
      if (!total.isNumber()) {
        throw new SonarException(Category.BAD_RESPONSE);
      }
      long count = total.asLong();
      if (count > cap && hi.isAfter(lo)) { // seconds are the finest grain Sonar filters by
        OffsetDateTime mid = lo.plusSeconds(Duration.between(lo, hi).getSeconds() / 2);
        window(lo, mid);
        window(mid.plusSeconds(1), hi);
        return;
      }
      windows++;
      truncated |= count > cap;
      int pages = (int) ((Math.min(count, cap) + PAGE - 1) / PAGE);
      // allMatch stops at the first page that reaches issues older than the watermark
      IntStream.rangeClosed(1, pages).allMatch(p -> take(p == 1 ? first : page(lo, hi, p)));
    }

    JsonNode page(OffsetDateTime lo, OffsetDateTime hi, int p) {
      return json(client.get(access, "/api/issues/search", "componentKeys=" + enc(key) + "&createdAfter="
          + enc(SONAR_TIME.format(lo)) + "&createdBefore=" + enc(SONAR_TIME.format(hi)) + "&s=UPDATE_DATE&asc=false&ps="
          + PAGE + "&p=" + p));
    }

    /** False once an issue older than the watermark is reached (results are sorted newest update first). */
    boolean take(JsonNode response) {
      JsonNode issues = response.path("issues");
      if (!issues.isArray()) {
        throw new SonarException(Category.BAD_RESPONSE);
      }
      for (JsonNode n : issues) {
        OffsetDateTime updated = time(n, "updateDate");
        if (updated == null) {
          throw new SonarException(Category.BAD_RESPONSE);
        }
        if (mark != null && updated.isBefore(mark)) {
          return false;
        }
        newest = newest == null || updated.isAfter(newest) ? updated : newest;
        String id = text(n, "key");
        ObjectNode wrapped = JSON.createObjectNode();
        wrapped.put("authorSource", "SCM_BLAME"); // issue.author is the blame email at analysis time, not a GitLab identity
        wrapped.put("attributionConfidence", "LOW");
        wrapped.set("issue", n);
        items.put(id, new Item("SONAR_ISSUE", "issue:" + id, wrapped.toString(), updated));
      }
      return true;
    }
  }

  private static String text(JsonNode n, String field) {
    JsonNode v = n.path(field);
    if (!v.isString() || v.asString().isEmpty()) {
      throw new SonarException(Category.BAD_RESPONSE);
    }
    return v.asString();
  }

  private static OffsetDateTime time(JsonNode n, String field) {
    JsonNode v = n.path(field);
    try {
      return v.isString() ? OffsetDateTime.parse(v.asString(), SONAR_TIME) : null;
    } catch (DateTimeParseException e) {
      throw new SonarException(Category.BAD_RESPONSE);
    }
  }

  private static JsonNode json(String body) {
    try {
      return JSON.readTree(body);
    } catch (JacksonException e) {
      throw new SonarException(Category.BAD_RESPONSE);
    }
  }

  private static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }
}
