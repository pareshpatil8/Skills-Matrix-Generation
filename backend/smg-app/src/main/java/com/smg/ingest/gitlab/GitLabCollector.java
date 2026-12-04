package com.smg.ingest.gitlab;

import static com.smg.ingest.gitlab.GitLabClient.id;
import static com.smg.ingest.gitlab.GitLabClient.text;
import static com.smg.ingest.gitlab.GitLabClient.time;

import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import com.smg.orchestration.TaskHandler;
import com.smg.orchestration.TaskSpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BinaryOperator;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Baseline and delta collection of one project as a resumable engine task (DRD §6.1, §6.3; PR-F009..F013, F046).
 * Lists are read newest first, so an object edited during a listing is newer than the watermark and is picked up by
 * the next run instead of being skipped. Each page commits its versions, its batch row and (last page only) the
 * cursor advance in one transaction (data-model rule 3). The checkpoint (next page link) is saved after the commit;
 * a crash in between re-reads one page, which the fingerprint check makes idempotent.
 */
@Component
public class GitLabCollector implements TaskHandler {
  public static final String TASK_TYPE = "GITLAB_COLLECT";

  enum Family {
    MERGE_REQUEST("/merge_requests?scope=all&state=all&order_by=updated_at&sort=desc&per_page=100", "updated_after",
        "updated_at"),
    COMMIT("/repository/commits?per_page=100", "since", "created_at"),
    PIPELINE("/pipelines?order_by=updated_at&sort=desc&per_page=100", "updated_after", "updated_at");

    final String list;
    final String afterParam;
    final String watermark;

    Family(String list, String afterParam, String watermark) {
      this.list = list;
      this.afterParam = afterParam;
      this.watermark = watermark;
    }
  }

  /** Ordered best to worst; a task keeps the worst status it saw per item. */
  enum Coverage { COLLECTED, TRUNCATED, UNAVAILABLE, FORBIDDEN }

  /** Baseline window (PR-F009): {@code from == null} is all history; any other instant is a custom start. */
  public record Window(Instant from) {
    public static final Window ALL = new Window(null);

    public static Window months(int months, Clock clock) {
      if (months != 6 && months != 12 && months != 24) {
        throw new IllegalArgumentException("baseline is 6, 12 or 24 months, a custom start or all history");
      }
      return new Window(OffsetDateTime.now(clock).minusMonths(months).toInstant());
    }
  }

  private record Item(Family family, String externalId, String payload, OffsetDateTime event,
      OffsetDateTime updated, Integer diffComplete, String reason, String stored) {
    /** Stored as collected. */
    Item(Family family, String externalId, String payload, OffsetDateTime event, OffsetDateTime updated,
        Integer diffComplete, String reason) {
      this(family, externalId, payload, event, updated, diffComplete, reason, payload);
    }
  }

  private record Checkpoint(int family, String next, OffsetDateTime max) {}

  private record Cursor(long id, OffsetDateTime watermark) {}

  private static final String TRUNCATED_REASON = "truncated by GitLab diff limits";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final BinaryOperator<Coverage> WORST = BinaryOperator.maxBy(Comparator.naturalOrder());
  private static final Family[] FAMILIES = Family.values();
  private static final GitLabClient.Page DENIED = new GitLabClient.Page(List.of(), null);

  private final GitLabEndpoints endpoints;
  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final TaskEngine engine;
  private final JobService jobs;
  private final GitFetchDiffTask gitFetch;
  private final Duration overlap;
  private final Clock clock;
  private final int maxPayloadBytes;

  @Autowired
  GitLabCollector(GitLabEndpoints endpoints, DataSource dataSource, PlatformTransactionManager txManager,
      TaskEngine engine, JobService jobs, GitFetchDiffTask gitFetch,
      @Value("${smg.gitlab.overlap:PT10M}") Duration overlap,
      @Value("${smg.gitlab.max-revision-payload-bytes:" + RevisionPayload.DEFAULT_CAP + "}") int maxPayloadBytes) {
    this(endpoints, dataSource, txManager, engine, jobs, gitFetch, overlap, Clock.systemUTC(), maxPayloadBytes);
  }

  GitLabCollector(GitLabEndpoints endpoints, DataSource dataSource, PlatformTransactionManager txManager,
      TaskEngine engine, JobService jobs, GitFetchDiffTask gitFetch, Duration overlap, Clock clock) {
    this(endpoints, dataSource, txManager, engine, jobs, gitFetch, overlap, clock, RevisionPayload.DEFAULT_CAP);
  }

  GitLabCollector(GitLabEndpoints endpoints, DataSource dataSource, PlatformTransactionManager txManager,
      TaskEngine engine, JobService jobs, GitFetchDiffTask gitFetch, Duration overlap, Clock clock,
      int maxPayloadBytes) {
    if (overlap.isNegative()) {
      throw new IllegalArgumentException("smg.gitlab.overlap must not be negative");
    }
    RevisionPayload.checkCap(maxPayloadBytes);
    this.maxPayloadBytes = maxPayloadBytes;
    this.endpoints = endpoints;
    this.jdbc = JdbcClient.create(dataSource);
    this.tx = new TransactionTemplate(txManager);
    this.engine = engine;
    this.jobs = jobs;
    this.gitFetch = gitFetch;
    this.overlap = overlap;
    this.clock = clock;
  }

  /**
   * Subscribes the run to the collection task of an ACTIVE project. The fingerprint is endpoint + project + window
   * + the run's as-of instant: runs with the same as-of share one task, a later sync gets a new one.
   */
  public long submit(long runId, long projectId, Window window, Instant asOf) {
    long endpointId = jdbc.sql("SELECT endpoint_id FROM gitlab_project WHERE id = ? AND status = 'ACTIVE'")
        .param(projectId).query(Long.class).optional()
        .orElseThrow(() -> new IllegalArgumentException("unknown or out-of-scope project " + projectId));
    String from = window.from() == null ? "all" : String.valueOf(window.from().getEpochSecond());
    String fingerprint = "gitlab:" + endpointId + ":" + projectId + ":" + from + ":" + asOf.getEpochSecond();
    return jobs.submitOrAttach(runId, new TaskSpec(TASK_TYPE, fingerprint, 0, Set.of())).taskId();
  }

  @Override
  public String taskType() {
    return TASK_TYPE;
  }

  /** Runs a claimed {@link #TASK_TYPE} task to completion, resuming from its checkpoint. */
  @Override
  public void run(Lease lease) {
    String[] key = lease.fingerprint().split(":");
    long endpointId = Long.parseLong(key[1]);
    long projectId = Long.parseLong(key[2]);
    OffsetDateTime from = key[3].equals("all") ? null
        : Instant.ofEpochSecond(Long.parseLong(key[3])).atOffset(ZoneOffset.UTC);
    engine.start(lease);
    try {
      GitLabEndpoints.Endpoint endpoint = endpoints.open(endpointId);
      endpoints.checkVersion(endpoint.client());
      long gitlabId = jdbc.sql("SELECT gitlab_project_id FROM gitlab_project WHERE id = ?").param(projectId)
          .query(Long.class).single();
      for (Checkpoint cp = checkpoint(lease.checkpointJson()); cp.family() < FAMILIES.length; ) {
        cp = page(lease, endpoint, projectId, gitlabId, from, cp);
      }
      engine.beginValidation(lease);
      engine.complete(lease, "{}");
    } catch (GitLabException e) {
      engine.fail(lease, e.getMessage(), e.retryable());
    }
  }

  /** Reads, stores and checkpoints one page; returns where to continue. */
  private Checkpoint page(Lease lease, GitLabEndpoints.Endpoint endpoint, long projectId, long gitlabId,
      OffsetDateTime from, Checkpoint cp) {
    Family family = FAMILIES[cp.family()];
    Cursor cursor = cursor(endpoint.id(), projectId, family);
    OffsetDateTime after = cursor.watermark() == null ? from : cursor.watermark().minus(overlap);
    String url = cp.next() != null ? cp.next() : "/projects/" + gitlabId + family.list
        + (after == null ? "" : "&" + family.afterParam + "=" + after.toInstant());
    OffsetDateTime started = now();
    Map<String, Coverage> coverage = new HashMap<>();
    GitLabClient.Page listing = read(() -> endpoint.client().page(url), family.name(), coverage, DENIED);
    List<Item> items = new ArrayList<>();
    OffsetDateTime max = cp.max();
    for (JsonNode n : listing.items()) {
      List<Item> fetched = fetch(endpoint.client(), gitlabId, family, n, coverage);
      items.addAll(fetched);
      Item item = fetched.get(0);
      max = max == null || item.updated().isAfter(max) ? item.updated() : max;
    }
    // The watermark only moves once the whole listing is stored; a denied page never moves it.
    boolean complete = listing.next() == null && listing != DENIED;
    OffsetDateTime newest = max;
    List<Long> truncated = tx.execute(s -> store(endpoint.id(), projectId, cursor.id(), items, newest, complete,
        after, lease.taskId(), coverage, started));
    truncated.forEach(gitFetch::submit); // after the commit, so the task can read the version (CR-04)
    Checkpoint result = listing.next() == null ? new Checkpoint(cp.family() + 1, null, null)
        : new Checkpoint(cp.family(), listing.next(), max);
    engine.heartbeat(lease);
    engine.checkpoint(lease, json(result));
    return result;
  }

  /** Returns the ids of the versions stored with a truncated diff. */
  private List<Long> store(long endpointId, long projectId, long cursorId, List<Item> items, OffsetDateTime newest,
      boolean complete, OffsetDateTime after, long taskId, Map<String, Coverage> coverage, OffsetDateTime started) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql("INSERT INTO collection_batch (cursor_id, object_count, started_at, finished_at) VALUES (?, ?, ?, ?)")
        .params(cursorId, items.size(), started, now()).update(key, "id");
    long batchId = key.getKey().longValue();
    List<Long> truncated = new ArrayList<>();
    for (Item item : items) {
      long objectId = object(endpointId, projectId, item);
      String fingerprint = digest("SHA-256", item.payload());
      List<String> revisions = jdbc.sql("SELECT content_fingerprint FROM source_object_version "
          + "WHERE source_object_id = ? ORDER BY revision DESC").param(objectId).query(String.class).list();
      // A commit is immutable (keyed by SHA): stored once, whether the branch listing or a merged MR saw it first.
      if (revisions.isEmpty() || item.family() != Family.COMMIT && !revisions.get(0).equals(fingerprint)) {
        KeyHolder version = new GeneratedKeyHolder();
        jdbc.sql("INSERT INTO source_object_version (source_object_id, revision, content_fingerprint, event_time, "
                + "updated_time, batch_id, payload_json, diff_complete, diff_incomplete_reason) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")
            .params(objectId, revisions.size() + 1, fingerprint, item.event(), item.updated(), batchId, item.stored(),
                item.diffComplete(), item.reason())
            .update(version, "id");
        if (TRUNCATED_REASON.equals(item.reason())) { // an unavailable diff has no commit ids to fetch
          truncated.add(version.getKey().longValue());
        }
      }
    }
    if (complete) { // never backwards: an overlap re-read can end below the stored watermark
      jdbc.sql("UPDATE source_sync_cursor SET last_successful_value = CASE WHEN last_successful_value IS NULL "
              + "OR last_successful_value < ? THEN ? ELSE last_successful_value END, overlap_boundary = ?, "
              + "updated_at = ? WHERE id = ?")
          .params(newest, newest, after, now(), cursorId).update();
    }
    for (Map.Entry<String, Coverage> e : coverage.entrySet()) {
      Coverage status = jdbc.sql("SELECT status FROM collection_coverage WHERE project_id = ? AND item = ? "
              + "AND task_id = ?").params(projectId, e.getKey(), taskId).query(String.class).optional()
          .map(old -> WORST.apply(Coverage.valueOf(old), e.getValue())).orElse(e.getValue());
      if (jdbc.sql("UPDATE collection_coverage SET status = ?, task_id = ?, updated_at = ? "
          + "WHERE project_id = ? AND item = ?").params(status.name(), taskId, now(), projectId, e.getKey()).update() == 0) {
        jdbc.sql("INSERT INTO collection_coverage (project_id, item, status, task_id, updated_at) VALUES (?, ?, ?, ?, ?)")
            .params(projectId, e.getKey(), status.name(), taskId, now()).update();
      }
    }
    return truncated;
  }

  /** Locks an existing object row so concurrent writers of the same object serialise on its revision numbers. */
  private long object(long endpointId, long projectId, Item item) {
    List<Long> found = jdbc.sql("SELECT id FROM source_object WHERE endpoint_id = ? AND object_type = ? "
        + "AND external_id = ? FOR UPDATE").params(endpointId, item.family().name(), item.externalId())
        .query(Long.class).list();
    if (!found.isEmpty()) {
      return found.get(0);
    }
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql("INSERT INTO source_object (endpoint_id, project_id, object_type, external_id) VALUES (?, ?, ?, ?)")
        .params(endpointId, projectId, item.family().name(), item.externalId()).update(key, "id");
    return key.getKey().longValue();
  }

  /** The listed object first; a merged non-squash MR adds its commits (PR-F012, R2 #2). */
  private List<Item> fetch(GitLabClient client, long gitlabId, Family family, JsonNode n, Map<String, Coverage> coverage) {
    OffsetDateTime event = time(n, "created_at");
    OffsetDateTime updated = time(n, family.watermark);
    String project = "/projects/" + gitlabId;
    return switch (family) {
      case MERGE_REQUEST -> {
        String mr = project + "/merge_requests/" + id(n, "iid");
        ObjectNode payload = JSON.createObjectNode();
        payload.set("merge_request", n);
        JsonNode commits = sub(() -> JSON.createArrayNode().addAll(client.all(mr + "/commits")), "MR_COMMITS", coverage);
        payload.set("commits", commits);
        JsonNode changes = sub(() -> changes(client, mr), "MR_CHANGES", coverage);
        if (truncated(changes) && !changes.has("diff_refs")) {
          // /diffs carries no diff_refs, and the MR list item has none either: the git diff task needs them
          JsonNode refs = sub(() -> client.get(mr), "MR_DIFF_REFS", new HashMap<>()).path("diff_refs");
          if (refs.isObject()) {
            ((ObjectNode) changes).set("diff_refs", refs);
          }
        }
        payload.set("changes", changes);
        payload.set("discussions", sub(() -> JSON.createArrayNode().addAll(client.all(mr + "/discussions")),
            "MR_DISCUSSIONS", coverage));
        payload.set("approvals", sub(() -> client.get(mr + "/approvals"), "MR_APPROVALS", coverage));
        String reason = changes.isNull() ? "changes unavailable" : truncated(changes) ? TRUNCATED_REASON : null;
        // The fingerprint covers the full content; the row keeps only what readers use, within the size cap.
        RevisionPayload.Stored stored = RevisionPayload.cap(RevisionPayload.slim(payload), maxPayloadBytes);
        if (stored.capped() && reason == null) {
          reason = RevisionPayload.CAPPED_REASON;
        }
        if (reason != null) {
          coverage.merge("MR_CHANGES", Coverage.TRUNCATED, WORST); // keeps FORBIDDEN/UNAVAILABLE when worse
        }
        List<Item> items = new ArrayList<>();
        items.add(new Item(family, String.valueOf(id(n, "id")), payload.toString(), event, updated, reason == null ? 1 : 0,
            reason, stored.json()));
        // A non-squash merge brings commits onto the default branch dated before the COMMIT watermark, which the
        // since-filtered listing never returns: store them here too.
        if ("merged".equals(n.path("state").asString()) && !n.path("squash").asBoolean()) {
          for (JsonNode c : commits) {
            OffsetDateTime created = time(c, "created_at");
            items.add(new Item(Family.COMMIT, gitlabId + ":" + text(c, "id"), c.toString(), created, created, null, null));
          }
        }
        yield items;
      }
      case COMMIT -> List.of(new Item(family, gitlabId + ":" + text(n, "id"), n.toString(), event, updated, null, null));
      case PIPELINE -> {
        ObjectNode payload = JSON.createObjectNode();
        String pipeline = project + "/pipelines/" + id(n, "id");
        // the list item has no triggering user; the single payload does (PIPELINE_TRIGGER attribution)
        JsonNode single = sub(() -> client.get(pipeline), "PIPELINE_DETAIL", coverage);
        payload.set("pipeline", single.isNull() ? n : single);
        payload.set("jobs", sub(() -> JSON.createArrayNode().addAll(client.all(pipeline + "/jobs")), "PIPELINE_JOBS",
            coverage));
        yield List.of(new Item(family, String.valueOf(id(n, "id")), payload.toString(), event, updated, null, null));
      }
    };
  }

  /**
   * Paginated {@code /diffs} (GitLab 15.7+), else {@code /changes} (deprecated, kept for API v4) only on 404. Both
   * come back as {@code {changes:[...], diff_refs?, overflow?}}, the shape the readers use.
   */
  private static JsonNode changes(GitLabClient client, String mr) {
    try {
      return JSON.createObjectNode().set("changes", JSON.createArrayNode().addAll(client.all(mr + "/diffs?per_page=100")));
    } catch (GitLabException e) {
      if (e.kind != GitLabException.Kind.NOT_FOUND) {
        throw e;
      }
      return client.get(mr + "/changes");
    }
  }

  /** {@code overflow} on the response, or a file GitLab cut ({@code too_large}, {@code collapsed}): CR-04. */
  private static boolean truncated(JsonNode changes) {
    boolean cut = changes.path("overflow").asBoolean();
    for (JsonNode file : changes.path("changes")) {
      cut |= file.path("too_large").asBoolean() || file.path("collapsed").asBoolean();
    }
    return cut;
  }

  /** A denied (403/404) read becomes a coverage gap and {@code denied}; any other failure propagates. */
  private static <T> T read(Supplier<T> read, String item, Map<String, Coverage> coverage, T denied) {
    try {
      T value = read.get();
      coverage.merge(item, Coverage.COLLECTED, WORST);
      return value;
    } catch (GitLabException e) {
      if (!e.denied()) {
        throw e;
      }
      coverage.merge(item, e.kind == GitLabException.Kind.FORBIDDEN ? Coverage.FORBIDDEN : Coverage.UNAVAILABLE,
          WORST);
      return denied;
    }
  }

  private static JsonNode sub(Supplier<JsonNode> read, String item, Map<String, Coverage> coverage) {
    return read(read, item, coverage, JSON.nullNode());
  }

  private Cursor cursor(long endpointId, long projectId, Family family) {
    String select = "SELECT id, last_successful_value FROM source_sync_cursor "
        + "WHERE endpoint_id = ? AND project_id = ? AND cursor_type = ?";
    List<Cursor> found = jdbc.sql(select).params(endpointId, projectId, family.name())
        .query((rs, n) -> new Cursor(rs.getLong(1), rs.getObject(2, OffsetDateTime.class))).list();
    if (found.isEmpty()) {
      jdbc.sql("INSERT INTO source_sync_cursor (endpoint_id, project_id, cursor_type) VALUES (?, ?, ?)")
          .params(endpointId, projectId, family.name()).update();
      return cursor(endpointId, projectId, family);
    }
    return found.get(0);
  }

  private OffsetDateTime now() {
    return OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
  }

  private static String json(Checkpoint cp) {
    ObjectNode o = JSON.createObjectNode().put("family", cp.family());
    if (cp.next() != null) {
      o.put("next", cp.next());
    }
    if (cp.max() != null) {
      o.put("max", cp.max().toString());
    }
    return o.toString();
  }

  private static Checkpoint checkpoint(String json) {
    if (json == null) {
      return new Checkpoint(0, null, null);
    }
    JsonNode cp = JSON.readTree(json);
    return new Checkpoint(cp.path("family").asInt(), cp.has("next") ? cp.get("next").asString() : null,
        cp.has("max") ? OffsetDateTime.parse(cp.get("max").asString()) : null);
  }

  public static String digest(String algorithm, String text) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(algorithm + " unavailable", e);
    }
  }
}
