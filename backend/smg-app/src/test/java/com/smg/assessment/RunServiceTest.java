package com.smg.assessment;

import static com.smg.audit.AuditService.Category.JOB_CONTROL;
import static com.smg.audit.AuditService.Outcome.FAILURE;
import static com.smg.audit.AuditService.Outcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.smg.assessment.RunService.RunType;
import com.smg.audit.AuditService;
import com.smg.evidence.SonarFixture;
import com.smg.extract.ExtractionTask;
import com.smg.identity.AttributionTask;
import com.smg.ingest.gitlab.GitLabCollector;
import com.smg.ingest.gitlab.GitLabDiscovery;
import com.smg.ingest.sonar.SonarCollectTask;
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.JobService;
import com.smg.orchestration.TaskSpec;
import com.smg.scoring.ScoringTask;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Run start: selector resolution, frozen scope, window, methodology pin, chain submission, state, scheduled delta. */
class RunServiceTest {
  static final OffsetDateTime NOW = OffsetDateTime.of(2026, 6, 15, 10, 30, 45, 123_000, ZoneOffset.UTC);
  static final OffsetDateTime CUTOFF = NOW.withSecond(0).withNano(0);

  final AssessmentDb db = new AssessmentDb();
  final AuditService audit = mock(AuditService.class);
  final GitLabCollector collector = mock(GitLabCollector.class);
  final GitLabDiscovery discovery = mock(GitLabDiscovery.class);
  final SonarCollectTask sonar = mock(SonarCollectTask.class);
  final AttributionTask attribution = mock(AttributionTask.class);
  final ExtractionTask extraction = mock(ExtractionTask.class);
  final ScoringTask scoring = mock(ScoringTask.class);
  final Clock clock = Clock.fixed(NOW.toInstant(), ZoneOffset.UTC);
  final RunService runs = new RunService(db.jdbc, db.txm, audit, collector, discovery, sonar, attribution, extraction, scoring, clock);
  final ProfileService profiles = new ProfileService(db.jdbc, db.txm, audit);
  final AtomicLong taskIds = new AtomicLong(100);

  {
    when(collector.submit(anyLong(), anyLong(), any(), any())).thenAnswer(i -> taskIds.incrementAndGet());
    when(sonar.submit(anyLong(), eq(db.ga), any())).thenReturn(Set.of(900L)); // only g/a has a Sonar link
    when(attribution.submit(anyLong(), anySet())).thenReturn(50L);
    when(extraction.submit(anyLong(), anySet())).thenReturn(60L);
  }

  @AfterEach
  void close() {
    db.close();
  }

  static Selectors select(Set<String> groups, Set<Long> projects, Set<Long> developers, Set<Long> exProjects,
      Set<Long> exDevelopers) {
    return new Selectors(groups, projects, developers, exProjects, exDevelopers, null, null, null, false);
  }

  static Selectors window(Integer months, OffsetDateTime from, OffsetDateTime to) {
    return new Selectors(null, null, null, null, null, months, from, to, false);
  }

  Map<String, Object> run(long id) {
    return db.jdbc.sql("SELECT * FROM assessment_run WHERE id = ?").param(id).query().singleRow();
  }

  static void assertStatus(Runnable call, HttpStatus status, String reason) {
    assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class, e -> {
      assertThat(e.getStatusCode()).isEqualTo(status);
      assertThat(e.getReason()).isEqualTo(reason);
    });
  }

  @Test
  void discoveryRunsBeforeTheScopeIsFrozen() {
    long[] found = new long[1];
    doAnswer(i -> {
      found[0] = db.project(77, "g/new", "ACTIVE");
      return 1;
    }).when(discovery).refresh(null);
    long id = runs.start(RunType.BASELINE, null, select(null, null, null, null, null), "op");
    assertThat(db.members("run_scope_project", id)).contains(found[0] + ":ALL_ACTIVE");
    runs.start(RunType.TARGETED_DELTA, null, select(null, Set.of(db.ga), null, null, null), "op");
    verify(discovery, times(1)).refresh(null); // a targeted delta names known projects: no discovery
  }

  @Test
  void noSelectionMeansEveryActiveProjectAndDeveloper() {
    long id = runs.start(RunType.BASELINE, null, select(null, null, null, null, null), "op");
    assertThat(db.members("run_scope_project", id)).containsExactly(db.ga + ":ALL_ACTIVE", db.gb + ":ALL_ACTIVE",
        db.gxc + ":ALL_ACTIVE");
    assertThat(db.members("run_scope_developer", id)).isEmpty(); // contributors are frozen after attribution
    assertThat(run(id).get("MEMBERS_FROZEN_AT")).isNull();
    assertThat(db.count("SELECT COUNT(*) FROM run_scope_project WHERE resolved_at = ?", NOW)).isEqualTo(3);
    assertThat(db.count("SELECT COUNT(*) FROM run_control WHERE run_id = ? AND paused = 0", id)).isOne();
    Map<String, Object> run = run(id);
    assertThat(run.get("RUN_TYPE")).isEqualTo("BASELINE");
    assertThat(run.get("PROFILE_VERSION_ID")).isNull();
    assertThat(run.get("EXECUTION_STATE")).isEqualTo("QUEUED");
    assertThat(run.get("PUBLICATION_STATE")).isEqualTo("UNPUBLISHED");
    verify(audit).record(JOB_CONTROL, "RUN_START", SUCCESS, "op", "RUN", String.valueOf(id), "BASELINE");
  }

  @Test
  void groupsSelectedMembersAndExclusionsResolveWithTheirReason() {
    long id = runs.start(RunType.TARGETED_DELTA, null,
        select(Set.of("g"), Set.of(db.gxc), Set.of(db.bob), Set.of(db.gb), Set.of()), "op");
    assertThat(db.members("run_scope_project", id)).containsExactly(db.ga + ":GROUP", db.gxc + ":SELECTED");
    assertThat(db.members("run_scope_developer", id)).containsExactly(db.bob + ":SELECTED");
    assertThat(run(id).get("MEMBERS_FROZEN_AT")).isEqualTo(NOW); // named developers are final at start
    long exact = runs.start(RunType.TARGETED_DELTA, null,
        select(Set.of("g/b"), Set.of(), Set.of(), Set.of(), Set.of(db.bob)), "op");
    assertThat(db.members("run_scope_project", exact)).containsExactly(db.gb + ":GROUP");
    assertThat(db.members("run_scope_developer", exact)).isEmpty();
    long excludedOnly = runs.start(RunType.TARGETED_DELTA, null,
        select(null, null, Set.of(db.bob), null, Set.of(db.bob)), "op");
    assertThat(db.members("run_scope_developer", excludedOnly)).isEmpty();
    assertThat(run(excludedOnly).get("MEMBERS_FROZEN_AT")).isEqualTo(NOW);
  }

  @Test
  void inactiveOrUnknownMembersAndEmptyScopesAreRefusedAuditedAndLeaveNothing() {
    for (Selectors bad : List.of(select(null, Set.of(db.old), null, null, null),
        select(null, Set.of(999L), null, null, null), select(null, null, Set.of(db.merged), null, null))) {
      assertThatThrownBy(() -> runs.start(RunType.BASELINE, null, bad, "op"))
          .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
            assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(e.getReason()).startsWith("Unknown or inactive member among [");
          });
    }
    assertStatus(() -> runs.start(RunType.BASELINE, null, select(Set.of("nope"), null, null, null, null), "op"),
        HttpStatus.BAD_REQUEST, "The scope has no ACTIVE project");
    assertStatus(() -> runs.start(RunType.BASELINE, null, null, "op"), HttpStatus.BAD_REQUEST,
        "Give either a profile or selectors");
    long profile = profiles.create("p", select(null, null, null, null, null), "op").profileId();
    assertStatus(() -> runs.start(RunType.BASELINE, profile, select(null, null, null, null, null), "op"),
        HttpStatus.BAD_REQUEST, "Give either a profile or selectors");
    assertStatus(() -> runs.start(RunType.BASELINE, 999L, null, "op"), HttpStatus.NOT_FOUND, "Unknown profile");
    verify(audit).record(JOB_CONTROL, "RUN_START", FAILURE, "op", "RUN", null, "Unknown profile");
    assertThat(db.count("SELECT COUNT(*) FROM assessment_run")).isZero();
    assertThat(db.count("SELECT COUNT(*) FROM run_control")).isZero();
    verifyNoInteractions(collector, sonar, attribution, extraction, scoring);
  }

  @Test
  void windowsAndCutoffAreFrozenAtStart() {
    long all = runs.start(RunType.BASELINE, null, window(null, null, null), "op");
    assertThat(run(all).get("WINDOW_FROM")).isNull();
    assertThat(run(all).get("SOURCE_CUTOFF")).isEqualTo(CUTOFF);
    long months = runs.start(RunType.BASELINE, null, window(12, null, null), "op");
    assertThat(run(months).get("WINDOW_FROM")).isEqualTo(CUTOFF.minusMonths(12));
    OffsetDateTime from = OffsetDateTime.parse("2025-01-01T00:00:00Z");
    long custom = runs.start(RunType.BASELINE, null, window(null, from, NOW), "op");
    assertThat(run(custom).get("WINDOW_FROM")).isEqualTo(from);
    assertThat(run(custom).get("SOURCE_CUTOFF")).isEqualTo(NOW);
    long open = runs.start(RunType.BASELINE, null, window(null, from, null), "op");
    assertThat(run(open).get("SOURCE_CUTOFF")).isEqualTo(CUTOFF);
    assertStatus(() -> runs.start(RunType.BASELINE, null, window(null, from, NOW.plusNanos(1_000)), "op"),
        HttpStatus.BAD_REQUEST, "The window cannot end in the future");
    // the collection tasks get the window start and the cutoff
    verify(collector).submit(months, db.ga, new GitLabCollector.Window(CUTOFF.minusMonths(12).toInstant()),
        CUTOFF.toInstant());
    verify(collector).submit(all, db.ga, GitLabCollector.Window.ALL, CUTOFF.toInstant());
  }

  @Test
  void theChainIsSubmittedAndScoringOnlyWithAnActiveMethodology() {
    long id = runs.start(RunType.BASELINE, null, select(null, Set.of(db.ga, db.gb), null, null, null), "op");
    verify(collector).submit(id, db.ga, GitLabCollector.Window.ALL, CUTOFF.toInstant());
    verify(collector).submit(id, db.gb, GitLabCollector.Window.ALL, CUTOFF.toInstant());
    verify(sonar).submit(id, db.ga, CUTOFF.toInstant());
    verify(sonar).submit(id, db.gb, CUTOFF.toInstant());
    verify(attribution).submit(id, Set.of(101L, 102L, 900L)); // both GitLab tasks and the linked Sonar project's
    verify(extraction).submit(id, Set.of(50L));
    verify(scoring, never()).submit(anyLong(), anyLong(), anySet());
    assertThat(run(id).get("METHODOLOGY_VERSION_ID")).isNull();

    long m = db.activeMethodology();
    long pinned = runs.start(RunType.BASELINE, null, select(null, Set.of(db.ga), null, null, null), "op");
    assertThat(((Number) run(pinned).get("METHODOLOGY_VERSION_ID")).longValue()).isEqualTo(m);
    verify(scoring).submit(pinned, m, Set.of()); // no dependency: SCORE runs after failed work too
  }

  /** Invariant 10: the scope key depends on the frozen members and the window spec only. */
  @Test
  void equalScopesShareAScopeKeyAndDifferentOnesDoNot() {
    String a = (String) run(runs.start(RunType.BASELINE, null, window(12, null, null), "op")).get("SCOPE_KEY");
    Clock later = Clock.offset(clock, java.time.Duration.ofDays(1));
    RunService tomorrow = new RunService(db.jdbc, db.txm, audit, collector, discovery, sonar, attribution, extraction, scoring, later);
    assertThat(run(tomorrow.start(RunType.SCHEDULED_DELTA, null, window(12, null, null), "op")).get("SCOPE_KEY"))
        .isEqualTo(a).asString().hasSize(36);
    assertThat(run(runs.start(RunType.BASELINE, null, window(6, null, null), "op")).get("SCOPE_KEY")).isNotEqualTo(a);
    assertThat(run(runs.start(RunType.BASELINE, null, select(null, null, null, Set.of(db.ga), null), "op"))
        .get("SCOPE_KEY")).isNotEqualTo(run(runs.start(RunType.BASELINE, null,
            select(null, null, null, null, Set.of(db.ann)), "op")).get("SCOPE_KEY"));
    assertThat(RunService.scopeKey(Set.of(2L, 1L), Set.of(), Set.of(3L), "ALL"))
        .isEqualTo(RunService.scopeKey(Set.of(1L, 2L), Set.of(), Set.of(3L), "ALL"))
        .isNotEqualTo(RunService.scopeKey(Set.of(3L), Set.of(), Set.of(1L, 2L), "ALL"))
        .isNotEqualTo(RunService.scopeKey(Set.of(), Set.of(1L, 2L), Set.of(3L), "ALL"));
  }

  /** AT-02, PR-F008: the run keeps its profile version and members whatever happens to the profile afterwards. */
  @Test
  void aFrozenScopeIsUnaffectedByLaterProfileEditsAndNewMembers() {
    ProfileService.Created p = profiles.create("team", select(Set.of("g"), null, null, null, null), "op");
    long id = runs.start(RunType.BASELINE, p.profileId(), null, "op");
    long v1 = db.count("SELECT id FROM profile_version WHERE profile_id = ? AND version_no = 1", p.profileId());
    assertThat(profiles.addVersion(p.profileId(), select(null, Set.of(db.gxc), null, null, null), "op")).isEqualTo(2);
    db.project(9, "g/new", "ACTIVE");
    assertThat(db.members("run_scope_project", id)).containsExactly(db.ga + ":GROUP", db.gb + ":GROUP");
    assertThat(((Number) run(id).get("PROFILE_VERSION_ID")).longValue()).isEqualTo(v1);
    long next = runs.start(RunType.BASELINE, p.profileId(), null, "op");
    assertThat(db.members("run_scope_project", next)).containsExactly(db.gxc + ":SELECTED");
    assertThat(run(next).get("SCOPE_KEY")).isNotEqualTo(run(id).get("SCOPE_KEY"));
  }

  /** PR-F012: one SCHEDULED_DELTA run per scheduled profile; one failing profile does not stop the others. */
  @Test
  void scheduledTickStartsARunPerScheduledProfile() {
    Selectors scheduled = new Selectors(null, Set.of(db.ga), null, null, null, null, null, null, true);
    profiles.create("a", scheduled, "op");
    profiles.create("manual", select(null, Set.of(db.gb), null, null, null), "op");
    profiles.create("broken", new Selectors(null, Set.of(db.gxc), null, null, null, null, null, null, true), "op");
    db.jdbc.sql("UPDATE gitlab_project SET status = 'MISSING' WHERE id = ?").param(db.gxc).update();
    profiles.create("c", scheduled, "op");
    assertThat(runs.startScheduled()).isEqualTo(2);
    verify(discovery, times(1)).refresh(null); // once per tick, not per profile
    assertThat(db.jdbc.sql("SELECT p.name FROM assessment_run r JOIN profile_version v ON v.id = r.profile_version_id "
        + "JOIN assessment_profile p ON p.id = v.profile_id WHERE r.run_type = 'SCHEDULED_DELTA' ORDER BY r.id")
        .query(String.class).list()).containsExactly("a", "c");
    verify(audit).record(eq(JOB_CONTROL), eq("RUN_START"), eq(FAILURE), eq("scheduler"), eq("RUN"), eq(null), any());
  }

  JobService jobs() {
    return new JobService(db.ds, db.txm, EngineFixture.engine(db.ds, clock), audit);
  }

  long task(JobService jobs, long run, String fp, String state, String deferred) {
    return task(jobs, run, "T", fp, state, deferred);
  }

  long task(JobService jobs, long run, String type, String fp, String state, String deferred) {
    long id = jobs.submitOrAttach(run, new TaskSpec(type, fp, 0, Set.of())).taskId();
    boolean leased = state.equals("LEASED");
    db.jdbc.sql("UPDATE analysis_task SET state = ?, deferred_reason = ?, pending_deps = ?, lease_owner = ?, "
        + "lease_until = ? WHERE id = ?").params(state, deferred, state.equals("PENDING") ? 1 : 0, leased ? "w" : null,
            leased ? NOW : null, id).update();
    return id;
  }

  String state(String... taskStates) {
    long run = runs.start(RunType.BASELINE, null, select(null, Set.of(db.ga), null, null, null), "op");
    JobService jobs = jobs();
    for (String s : taskStates) {
      String[] parts = s.split("/");
      task(jobs, run, run + s + taskIds.incrementAndGet(), parts[0], parts.length > 1 ? parts[1] : null);
    }
    String state = runs.state(run);
    assertThat(run(run).get("EXECUTION_STATE")).isEqualTo(state);
    return state;
  }

  @Test
  void executionStateIsDerivedFromTheRunsTasksAndStored() {
    assertThat(state()).isEqualTo("QUEUED");
    assertThat(state("READY", "PENDING")).isEqualTo("QUEUED");
    assertThat(state("READY", "LEASED")).isEqualTo("RUNNING");
    assertThat(state("READY", "SUCCEEDED")).isEqualTo("RUNNING");
    assertThat(state("RETRY_WAIT")).isEqualTo("RUNNING"); // a plain retry is not an external wait
    assertThat(state("RETRY_WAIT/qwen down", "SUCCEEDED")).isEqualTo("WAITING_EXTERNAL");
    assertThat(state("RETRY_WAIT/qwen down", "READY")).isEqualTo("RUNNING");
    assertThat(state("READY/stale reason")).isEqualTo("QUEUED");
    assertThat(state("SUCCEEDED", "SUCCEEDED")).isEqualTo("SUCCEEDED");
    assertThat(state("SUCCEEDED", "QUARANTINED")).isEqualTo("SUCCEEDED_WITH_LIMITATIONS");
    assertThat(state("FAILED_TERMINAL", "CANCELED")).isEqualTo("FAILED");
    long run = runs.start(RunType.BASELINE, null, select(null, Set.of(db.ga), null, null, null), "op");
    JobService jobs = jobs();
    task(jobs, run, "c1", "READY", null);
    task(jobs, run, "c2", "SUCCEEDED", null);
    jobs.cancel(run, "op");
    assertThat(runs.state(run)).isEqualTo("CANCELLED");
    jobs.submitOrAttach(run, new TaskSpec("T", "c2", 0, Set.of())); // re-attached: no longer cancelled
    assertThat(runs.state(run)).isEqualTo("SUCCEEDED");
    assertStatus(() -> runs.state(999), HttpStatus.NOT_FOUND, "Unknown run");
  }

  /** CR-08: every task succeeded but a frozen project was only partly collected, so the run has limitations. */
  @Test
  void aLimitedSourceGivesSucceededWithLimitations() {
    long run = runs.start(RunType.BASELINE, null, select(null, Set.of(db.ga), null, null, null), "op");
    long t = task(jobs(), run, "lim", "SUCCEEDED", null);
    db.jdbc.sql("INSERT INTO collection_coverage (project_id, item, status, task_id, updated_at) "
        + "VALUES (?, 'COMMIT', 'COLLECTED', ?, ?)").params(db.ga, t, NOW).update();
    db.jdbc.sql("INSERT INTO collection_coverage (project_id, item, status, task_id, updated_at) "
        + "VALUES (?, 'PIPELINE', 'TRUNCATED', ?, ?)").params(db.gb, t, NOW).update();
    assertThat(RunStates.of(db.jdbc, run)).isEqualTo(new RunStates.Completion("SUCCEEDED", 1, 1, Map.of(), List.of()));
    db.jdbc.sql("UPDATE collection_coverage SET project_id = ? WHERE item = 'PIPELINE'").param(db.ga).update();
    RunStates.Completion limited = RunStates.of(db.jdbc, run);
    assertThat(limited).isEqualTo(new RunStates.Completion("SUCCEEDED_WITH_LIMITATIONS", 1, 1, Map.of(),
        List.of("g/a PIPELINE TRUNCATED")));
    assertThat(limited.complete()).isTrue();
    assertThat(limited.coverageJson()).isEqualTo("{\"executionState\":\"SUCCEEDED_WITH_LIMITATIONS\",\"tasks\":1,"
        + "\"succeeded\":1,\"failedTasks\":{},\"limitedSources\":[\"g/a PIPELINE TRUNCATED\"]}");
    assertThat(new RunStates.Completion("FAILED", 1, 0, Map.of(), List.of()).complete()).isFalse();
    assertThat(new RunStates.Completion("RUNNING", 1, 0, Map.of(), List.of()).complete()).isFalse();
  }

  /** R6 #3: a Sonar coverage row of a frozen project that is not AVAILABLE is a disclosed limitation. */
  @Test
  void aSonarLimitationOfAFrozenProjectGivesSucceededWithLimitations() {
    long run = runs.start(RunType.BASELINE, null, select(null, Set.of(db.ga), null, null, null), "op");
    task(jobs(), run, "lim", "SUCCEEDED", null);
    SonarFixture inScope = new SonarFixture(db.jdbc, db.ga, "sa");
    inScope.coverage("ISSUES", "AVAILABLE");
    new SonarFixture(db.jdbc, db.gb, "sb").coverage("FIX_ATTRIBUTION", "UNAVAILABLE"); // not frozen in this run
    assertThat(RunStates.of(db.jdbc, run).state()).isEqualTo("SUCCEEDED");
    inScope.coverage("FIX_ATTRIBUTION", "UNAVAILABLE");
    inScope.coverage("DEVELOPER_COVERAGE", "UNAVAILABLE");
    assertThat(RunStates.of(db.jdbc, run)).isEqualTo(new RunStates.Completion("SUCCEEDED_WITH_LIMITATIONS", 1, 1,
        Map.of(), List.of("sonar:sa DEVELOPER_COVERAGE UNAVAILABLE", "sonar:sa FIX_ATTRIBUTION UNAVAILABLE")));
  }

  RunStates.Completion completion(String... typedStates) {
    long run = runs.start(RunType.BASELINE, null, select(null, Set.of(db.ga), null, null, null), "op");
    JobService jobs = jobs();
    for (String s : typedStates) {
      String[] p = s.split("/");
      task(jobs, run, p[0], run + s + taskIds.incrementAndGet(), p[1], p.length > 2 ? p[2] : null);
    }
    return RunStates.of(db.jdbc, run);
  }

  /** CR-08 with SCORE: failed work limits the run, no successful work fails it, SCORE's own wait is internal. */
  @Test
  void scoreDoesNotCountAsTheRunsWork() {
    RunStates.Completion limited = completion("ANALYZE/SUCCEEDED", "ANALYZE/FAILED_TERMINAL", "SCORE/SUCCEEDED");
    assertThat(limited.state()).isEqualTo("SUCCEEDED_WITH_LIMITATIONS");
    assertThat(limited.failedTasks()).isEqualTo(Map.of("ANALYZE", 1L));
    assertThat(completion("COLLECT/FAILED_TERMINAL", "EXTRACT/CANCELED", "SCORE/SUCCEEDED"))
        .isEqualTo(new RunStates.Completion("FAILED", 3, 1, Map.of("COLLECT", 1L, "EXTRACT", 1L), List.of()));
    assertThat(completion("SCORE/SUCCEEDED").state()).isEqualTo("SUCCEEDED"); // a RESCORE run has only SCORE
    assertThat(completion("SCORE/FAILED_TERMINAL").state()).isEqualTo("FAILED");
    assertThat(completion("ANALYZE/SUCCEEDED", "SCORE/RETRY_WAIT/waiting").state()).isEqualTo("RUNNING");
    assertThat(completion("ANALYZE/RETRY_WAIT/qwen down", "SCORE/RETRY_WAIT/waiting").state())
        .isEqualTo("WAITING_EXTERNAL");
    assertThat(completion("ANALYZE/RETRY_WAIT/qwen down", "ANALYZE/SUCCEEDED").state()).isEqualTo("WAITING_EXTERNAL");
  }

  /** Methodology activation: a RESCORE run copies the frozen scope, window and cutoff and pins the new methodology. */
  @Test
  void aRescoreRunCopiesTheFrozenScopeOfItsSource() {
    long p = profiles.create("p", new Selectors(null, Set.of(db.ga), Set.of(db.bob), null, null, 12, null, null, null),
        "op").profileId();
    long source = runs.start(RunType.BASELINE, p, null, "op");
    long m = db.activeMethodology();
    long copy = new org.springframework.transaction.support.TransactionTemplate(db.txm)
        .execute(s -> runs.rescoreRun(source, m));
    Map<String, Object> a = run(source);
    Map<String, Object> b = run(copy);
    assertThat(b.get("RUN_TYPE")).isEqualTo("RESCORE");
    assertThat(((Number) b.get("METHODOLOGY_VERSION_ID")).longValue()).isEqualTo(m);
    for (String column : List.of("PROFILE_VERSION_ID", "SCOPE_JSON", "SCOPE_KEY", "WINDOW_FROM", "SOURCE_CUTOFF")) {
      assertThat(b.get(column)).as(column).isEqualTo(a.get(column)).isNotNull();
    }
    assertThat(db.members("run_scope_project", copy)).isEqualTo(db.members("run_scope_project", source))
        .containsExactly(db.ga + ":SELECTED");
    assertThat(db.members("run_scope_developer", copy)).containsExactly(db.bob + ":SELECTED");
    assertThat(db.count("SELECT COUNT(*) FROM run_control WHERE run_id = ?", copy)).isOne();
  }

  @Test
  void profilesAreVersionedAppendOnlyAndAudited() {
    ProfileService.Created p = profiles.create("team", select(null, null, null, null, null), "op");
    assertThat(p.versionNo()).isOne();
    verify(audit).record(AuditService.Category.CONFIG, "PROFILE_CREATED", SUCCESS, "op", "PROFILE",
        String.valueOf(p.profileId()), "team");
    assertStatus(() -> profiles.create("team", select(null, null, null, null, null), "op"), HttpStatus.CONFLICT,
        "A profile with this name exists");
    assertThat(profiles.addVersion(p.profileId(), window(6, null, null), "op")).isEqualTo(2);
    assertThat(profiles.addVersion(p.profileId(), window(24, null, null), "op")).isEqualTo(3);
    verify(audit).record(AuditService.Category.CONFIG, "PROFILE_VERSION_ADDED", SUCCESS, "op", "PROFILE",
        String.valueOf(p.profileId()), "v3");
    assertThat(db.jdbc.sql("SELECT v.version_no || ' ' || v.selectors_json FROM assessment_profile p "
        + "JOIN profile_version v ON v.id = p.current_version_id WHERE p.id = ?").param(p.profileId())
        .query(String.class).single()).startsWith("3 {").contains("\"months\":24");
    assertThat(db.jdbc.sql("SELECT owner_id FROM assessment_profile").query(Long.class).single())
        .isEqualTo(db.count("SELECT id FROM app_user WHERE username = 'op'"));
    assertStatus(() -> profiles.addVersion(999, window(6, null, null), "op"), HttpStatus.NOT_FOUND, "Unknown profile");
    assertThat(db.count("SELECT COUNT(*) FROM profile_version")).isEqualTo(3);
  }
}
