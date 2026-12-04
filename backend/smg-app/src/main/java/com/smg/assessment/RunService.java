package com.smg.assessment;

import static com.smg.audit.AuditService.Category.JOB_CONTROL;

import com.smg.audit.AuditService;
import com.smg.extract.ExtractionTask;
import com.smg.identity.AttributionTask;
import com.smg.ingest.gitlab.GitLabCollector;
import com.smg.ingest.gitlab.GitLabDiscovery;
import com.smg.ingest.sonar.SonarCollectTask;
import com.smg.scoring.ScoringTask;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Assessment runs (PR-F003, F007-F009, F012-F015). Start resolves the selectors once, freezes members, window, cutoff
 * and the ACTIVE methodology in one transaction, then submits collection -> attribution -> extraction (-> analysis,
 * submitted by extraction) -> SCORE through JobService. Fingerprints make every run type process only missing,
 * changed or invalidated work and let overlapping runs share tasks; run types differ only in why they started.
 */
@Service
public class RunService {
  public enum RunType { BASELINE, SCHEDULED_DELTA, TARGETED_DELTA }

  private record Run(Long profileVersionId, String scopeJson, String scopeKey, String runType,
      OffsetDateTime windowFrom, OffsetDateTime sourceCutoff, OffsetDateTime membersFrozenAt) {
  }

  private record Member(long id, String path) {
  }

  private record Opened(long id, OffsetDateTime windowFrom, OffsetDateTime cutoff, Long methodology,
      Set<Long> projects) {
  }

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final AuditService audit;
  private final GitLabCollector collector;
  private final GitLabDiscovery discovery;
  private final SonarCollectTask sonar;
  private final AttributionTask attribution;
  private final ExtractionTask extraction;
  private final ScoringTask scoring;
  private final Clock clock;

  RunService(JdbcClient jdbc, PlatformTransactionManager txManager, AuditService audit, GitLabCollector collector,
      GitLabDiscovery discovery, SonarCollectTask sonar, AttributionTask attribution, ExtractionTask extraction, ScoringTask scoring, Clock clock) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txManager);
    this.audit = audit;
    this.collector = collector;
    this.discovery = discovery;
    this.sonar = sonar;
    this.attribution = attribution;
    this.extraction = extraction;
    this.scoring = scoring;
    this.clock = clock;
  }

  /**
   * Starts a run from a profile's current version or ad hoc selectors (exactly one); returns its id. Audited. Project
   * discovery runs first (outside the scope transaction), except for a TARGETED_DELTA: it names known projects, and the
   * webhook drain discovers unknown ones itself.
   */
  public long start(RunType type, Long profileId, Selectors adHoc, String actor) {
    if (type != RunType.TARGETED_DELTA) {
      discovery.refresh(null);
    }
    return begin(type, profileId, adHoc, actor);
  }

  private long begin(RunType type, Long profileId, Selectors adHoc, String actor) {
    Opened run;
    try {
      run = tx.execute(s -> open(type, profileId, adHoc));
    } catch (ResponseStatusException e) {
      audit.record(JOB_CONTROL, "RUN_START", AuditService.Outcome.FAILURE, actor, "RUN", null, e.getReason());
      throw e;
    }
    submitChain(run);
    audit.record(JOB_CONTROL, "RUN_START", AuditService.Outcome.SUCCESS, actor, "RUN", String.valueOf(run.id()),
        type.name());
    return run.id();
  }

  /** Discovers projects once, then one SCHEDULED_DELTA run per scheduled profile (PR-F012); returns how many started. */
  public int startScheduled() {
    discovery.refresh(null);
    int started = 0;
    for (Map.Entry<Long, Selectors> p : currentVersions().entrySet()) {
      if (p.getValue().scheduled()) {
        try {
          begin(RunType.SCHEDULED_DELTA, p.getKey(), null, "scheduler");
          started++;
        } catch (ResponseStatusException e) {
          // audited by start; the other profiles still run
        }
      }
    }
    return started;
  }

  /**
   * A RESCORE run with the frozen scope, window and cutoff of {@code sourceRun}, pinned to {@code methodologyId}, in
   * the caller's transaction (methodology activation). Returns its id; the caller enqueues the SCORE task.
   */
  public long rescoreRun(long sourceRun, long methodologyId) {
    Run src = jdbc.sql("SELECT profile_version_id, scope_json, scope_key, run_type, window_from, source_cutoff, "
        + "members_frozen_at FROM assessment_run WHERE id = ?").param(sourceRun).query(Run.class).single();
    long id = insert(new Run(src.profileVersionId(), src.scopeJson(), src.scopeKey(), "RESCORE", src.windowFrom(),
        src.sourceCutoff(), src.membersFrozenAt()), methodologyId);
    OffsetDateTime now = now();
    jdbc.sql("INSERT INTO run_scope_developer (run_id, developer_id, inclusion_reason, resolved_at) "
        + "SELECT ?, developer_id, inclusion_reason, ? FROM run_scope_developer WHERE run_id = ?")
        .params(id, now, sourceRun).update();
    jdbc.sql("INSERT INTO run_scope_project (run_id, project_id, inclusion_reason, resolved_at) "
        + "SELECT ?, project_id, inclusion_reason, ? FROM run_scope_project WHERE run_id = ?")
        .params(id, now, sourceRun).update();
    return id;
  }

  /** Derives the run's execution state from its tasks (CR-08, {@link RunStates}), stores and returns it. */
  public String state(long runId) {
    return RunStates.of(jdbc, runId).state();
  }

  /**
   * Scope key: equal scopes give the same key (invariant 10). A dynamic developer scope (no named developers) is
   * identified by its exclusions, as its contributors are only frozen later.
   */
  static String scopeKey(Set<Long> developers, Set<Long> excluded, Set<Long> projects, String windowSpec) {
    String canonical = "d=" + new TreeSet<>(developers) + ";x=" + new TreeSet<>(excluded) + ";p="
        + new TreeSet<>(projects) + ";w=" + windowSpec;
    return UUID.nameUUIDFromBytes(canonical.getBytes(StandardCharsets.UTF_8)).toString(); // a key, not a secret
  }

  /** A scope read from a profile's current version or ad hoc selectors (exactly one). */
  record Scope(Long versionId, Selectors selectors) {
  }

  static Scope scope(JdbcClient jdbc, Long profileId, Selectors adHoc) {
    if ((profileId == null) == (adHoc == null)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Give either a profile or selectors");
    }
    if (profileId == null) {
      return new Scope(null, adHoc);
    }
    Long versionId = jdbc.sql("SELECT current_version_id FROM assessment_profile WHERE id = ?").param(profileId)
        .query(Long.class).optional()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown profile"));
    return new Scope(versionId, read(jdbc.sql("SELECT selectors_json FROM profile_version WHERE id = ?")
        .param(versionId).query(String.class).single()));
  }

  /** The window end: the custom end, else {@code now} to the minute (runs of one minute share collection tasks). */
  static OffsetDateTime cutoff(Selectors sel, OffsetDateTime now) {
    OffsetDateTime cutoff = sel.to() != null ? sel.to() : now.truncatedTo(ChronoUnit.MINUTES);
    if (cutoff.isAfter(now)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The window cannot end in the future");
    }
    return cutoff;
  }

  /** The ACTIVE projects the selectors resolve to, with the reason each is included; none is a 400. */
  static Map<Long, String> projects(JdbcClient jdbc, Selectors sel) {
    Map<Long, String> projects = resolve(jdbc.sql("SELECT id, path_with_namespace AS path FROM gitlab_project "
        + "WHERE status = 'ACTIVE'").query(Member.class).list(), sel.projects(), sel.groups(), sel.excludeProjects());
    if (projects.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The scope has no ACTIVE project");
    }
    return projects;
  }

  /** Named developers are final at launch; a dynamic scope (none named) is empty here and freezes after attribution. */
  static Map<Long, String> developers(JdbcClient jdbc, Selectors sel) {
    return sel.developers().isEmpty() ? Map.of() : resolve(jdbc.sql("SELECT id, username "
        + "AS path FROM developer WHERE status = 'ACTIVE'").query(Member.class).list(), sel.developers(), Set.of(),
        sel.excludeDevelopers());
  }

  private Opened open(RunType type, Long profileId, Selectors adHoc) {
    Scope scope = scope(jdbc, profileId, adHoc);
    Long versionId = scope.versionId();
    Selectors sel = scope.selectors();
    OffsetDateTime now = now();
    OffsetDateTime cutoff = cutoff(sel, now);
    Map<Long, String> projects = projects(jdbc, sel);
    Map<Long, String> developers = developers(jdbc, sel);
    Long methodology = jdbc.sql("SELECT id FROM methodology_version WHERE status = 'ACTIVE'").query(Long.class)
        .optional().orElse(null);
    OffsetDateTime from = sel.windowFrom(cutoff);
    long id = insert(new Run(versionId, ProfileService.JSON.writeValueAsString(sel), scopeKey(developers.keySet(),
        sel.excludeDevelopers(), projects.keySet(), sel.windowSpec()), type.name(), from, cutoff,
        sel.developers().isEmpty() ? null : now), methodology);
    developers.forEach((dev, why) -> jdbc.sql("INSERT INTO run_scope_developer (run_id, developer_id, "
        + "inclusion_reason, resolved_at) VALUES (?, ?, ?, ?)").params(id, dev, why, now).update());
    projects.forEach((project, why) -> jdbc.sql("INSERT INTO run_scope_project (run_id, project_id, "
        + "inclusion_reason, resolved_at) VALUES (?, ?, ?, ?)").params(id, project, why, now).update());
    return new Opened(id, from, cutoff, methodology, projects.keySet());
  }

  /**
   * Members by id with their inclusion reason: SELECTED, GROUP (path under a group prefix) or, with no selection at
   * all, ALL_ACTIVE; exclusions win. A selected id that is not ACTIVE is refused.
   */
  private static Map<Long, String> resolve(List<Member> active, Set<Long> selected, Set<String> groups,
      Set<Long> excluded) {
    Map<Long, String> members = new TreeMap<>();
    for (Member m : active) {
      if (selected.contains(m.id())) {
        members.put(m.id(), "SELECTED");
      } else if (groups.stream().anyMatch(g -> m.path().equals(g) || m.path().startsWith(g + "/"))) {
        members.put(m.id(), "GROUP");
      } else if (selected.isEmpty() && groups.isEmpty()) {
        members.put(m.id(), "ALL_ACTIVE");
      }
    }
    if (!active.stream().map(Member::id).collect(Collectors.toSet()).containsAll(selected)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown or inactive member among " + selected);
    }
    members.keySet().removeAll(excluded);
    return members;
  }

  private long insert(Run run, Long methodology) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql("INSERT INTO assessment_run (profile_version_id, scope_json, scope_key, run_type, window_from, "
        + "source_cutoff, members_frozen_at, methodology_version_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
        .params(run.profileVersionId(), run.scopeJson(), run.scopeKey(), run.runType(), run.windowFrom(),
            run.sourceCutoff(), run.membersFrozenAt(), methodology).update(key, "id");
    long id = key.getKey().longValue();
    jdbc.sql("INSERT INTO run_control (run_id) VALUES (?)").param(id).update();
    return id;
  }

  private void submitChain(Opened run) {
    GitLabCollector.Window window = new GitLabCollector.Window(run.windowFrom() == null ? null
        : run.windowFrom().toInstant());
    Set<Long> collection = new HashSet<>();
    for (long p : run.projects()) {
      collection.add(collector.submit(run.id(), p, window, run.cutoff().toInstant()));
      collection.addAll(sonar.submit(run.id(), p, run.cutoff().toInstant())); // before attribution: SONAR_AUTHOR links
    }
    extraction.submit(run.id(), Set.of(attribution.submit(run.id(), collection)));
    if (run.methodology() != null) {
      // No task dependency: SCORE waits until every other task of the run is terminal, failed ones included (CR-08).
      scoring.submit(run.id(), run.methodology(), Set.of());
    }
  }

  private Map<Long, Selectors> currentVersions() {
    Map<Long, Selectors> out = new LinkedHashMap<>();
    jdbc.sql("SELECT p.id, v.selectors_json FROM assessment_profile p JOIN profile_version v "
        + "ON v.id = p.current_version_id ORDER BY p.id").query(rs -> {
          out.put(rs.getLong(1), read(rs.getString(2)));
        });
    return out;
  }

  static Selectors read(String json) {
    return ProfileService.JSON.readValue(json, Selectors.class);
  }

  // Columns hold microseconds.
  private OffsetDateTime now() {
    return OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
  }
}
