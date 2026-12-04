package com.smg.assessment;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Profiles and runs (PR-F003, F007-F009). Denials are audited by the shared 403 handler, outcomes by the services.
 * Pause, resume, cancel, retry and reprioritise are the job controls under /api/v1/jobs/runs/{runId} (CONTROL_JOBS).
 * A launch needs an Idempotency-Key (DRD §11.1): a retry with the same key returns the first run.
 */
@RestController
@RequestMapping("/api/v1")
class AssessmentController {
  record NewProfile(@NotBlank @Size(max = 200) String name, @NotNull @Valid Selectors selectors) {
  }

  record NewRun(@NotNull RunService.RunType runType, @Positive Long profileId, @Valid Selectors selectors) {
  }

  record EstimateRequest(@Positive Long profileId, @Valid Selectors selectors) {
  }

  record RunId(long runId) {
  }

  record Version(int versionNo) {
  }

  record Run(long id, String runType, Long profileVersionId, String scopeKey, OffsetDateTime windowFrom,
      OffsetDateTime sourceCutoff, Long methodologyVersionId, String executionState, String publicationState,
      List<Long> developers, List<Long> projects) {
  }

  record RunRow(long id, String runType, String scopeKey, String executionState, String publicationState,
      OffsetDateTime createdAt) {
  }

  record Page<T>(List<T> items, long total, int page, int size) {
  }

  private final JdbcClient jdbc;
  private final ProfileService profiles;
  private final RunService runs;
  private final RunEstimate estimates;

  AssessmentController(JdbcClient jdbc, ProfileService profiles, RunService runs, RunEstimate estimates) {
    this.jdbc = jdbc;
    this.profiles = profiles;
    this.runs = runs;
    this.estimates = estimates;
  }

  @PostMapping("/assessment-profiles")
  @PreAuthorize("hasAuthority('RUN_ASSESSMENT')")
  @ResponseStatus(HttpStatus.CREATED)
  ProfileService.Created createProfile(@Valid @RequestBody NewProfile body, Authentication auth) {
    return profiles.create(body.name(), body.selectors(), auth.getName());
  }

  @PostMapping("/assessment-profiles/{id}/versions")
  @PreAuthorize("hasAuthority('RUN_ASSESSMENT')")
  @ResponseStatus(HttpStatus.CREATED)
  Version addVersion(@PathVariable("id") long id, @Valid @RequestBody Selectors body, Authentication auth) {
    return new Version(profiles.addVersion(id, body, auth.getName()));
  }

  @PostMapping("/assessment-runs")
  @PreAuthorize("hasAuthority('RUN_ASSESSMENT')")
  @ResponseStatus(HttpStatus.CREATED)
  RunId start(@Valid @RequestBody NewRun body,
      @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 100) String key, Authentication auth) {
    String user = auth.getName();
    try {
      jdbc.sql("INSERT INTO run_launch (requester, idempotency_key) VALUES (?, ?)").params(user, key).update();
    } catch (DuplicateKeyException retry) {
      return new RunId(jdbc.sql("SELECT run_id FROM run_launch WHERE requester = ? AND idempotency_key = ?")
          .params(user, key).query(Long.class).optional()
          .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "This launch is still in progress")));
    }
    long run;
    try {
      run = runs.start(body.runType(), body.profileId(), body.selectors(), user);
    } catch (RuntimeException e) {
      jdbc.sql("DELETE FROM run_launch WHERE requester = ? AND idempotency_key = ?").params(user, key).update();
      throw e;
    }
    jdbc.sql("UPDATE run_launch SET run_id = ? WHERE requester = ? AND idempotency_key = ?").params(run, user, key)
        .update();
    return new RunId(run);
  }

  /** Expected work of a launch (UI-09): read-only, so a POST only to carry the selectors; nothing is written. */
  @PostMapping("/assessment-runs/estimate")
  @PreAuthorize("hasAuthority('RUN_ASSESSMENT')")
  RunEstimate.Estimate estimate(@Valid @RequestBody EstimateRequest body) {
    return estimates.of(body.profileId(), body.selectors());
  }

  /** Runs, newest first, with the execution state as last derived (GET /assessment-runs/{id} re-derives it). */
  @GetMapping("/assessment-runs")
  @PreAuthorize("hasAnyAuthority('RUN_ASSESSMENT', 'VIEW_ASSESSMENTS')")
  Page<RunRow> runs(@RequestParam(name = "page", defaultValue = "0") @Min(0) @Max(1_000_000) int page,
      @RequestParam(name = "size", defaultValue = "50") @Min(1) @Max(200) int size) {
    long total = jdbc.sql("SELECT COUNT(*) FROM assessment_run").query(Long.class).single();
    List<RunRow> items = jdbc.sql("SELECT id, run_type, scope_key, execution_state, publication_state, created_at "
        + "FROM assessment_run ORDER BY created_at DESC, id DESC OFFSET ? ROWS FETCH NEXT ? ROWS ONLY")
        .params((long) page * size, size)
        .query((rs, n) -> new RunRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
            rs.getString(5), rs.getObject(6, OffsetDateTime.class))).list();
    return new Page<>(items, total, page, size);
  }

  /** The run with its frozen members; the execution state is derived from its tasks and stored on each read. */
  @GetMapping("/assessment-runs/{id}")
  @PreAuthorize("hasAnyAuthority('RUN_ASSESSMENT', 'VIEW_ASSESSMENTS')")
  Run run(@PathVariable("id") long id) {
    String state = runs.state(id);
    return jdbc.sql("SELECT id, run_type, profile_version_id, scope_key, window_from, source_cutoff, "
        + "methodology_version_id, publication_state FROM assessment_run WHERE id = ?").param(id)
        .query((rs, n) -> new Run(rs.getLong(1), rs.getString(2), rs.getObject(3, Long.class), rs.getString(4),
            rs.getObject(5, OffsetDateTime.class), rs.getObject(6, OffsetDateTime.class), rs.getObject(7, Long.class),
            state, rs.getString(8), members("run_scope_developer", "developer_id", id),
            members("run_scope_project", "project_id", id)))
        .single();
  }

  private List<Long> members(String table, String column, long runId) {
    return jdbc.sql("SELECT " + column + " FROM " + table + " WHERE run_id = ? ORDER BY " + column).param(runId)
        .query(Long.class).list();
  }
}
