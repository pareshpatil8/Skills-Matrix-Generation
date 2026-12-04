package com.smg.publication;

import com.smg.assessment.RunStates;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Read API over published results (CR-08, PR-F029, PR-F030, AT-09), paginated, one query per page plus one for the
 * methodologies' experimental flags (no N+1). An INSUFFICIENT result carries its reason and no number.
 */
@RestController
@RequestMapping("/api/v1")
@PreAuthorize("hasAuthority('VIEW_ASSESSMENTS')")
class PublicationController {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String SCORE_COLUMNS = "s.id AS score_id, s.developer_id, d.username, s.competency_id, "
      + "c.code AS competency, s.evidence_state, s.proficiency, s.eci, s.explanation_json, s.methodology_version_id, "
      + "s.as_of";
  private static final String SCORE_JOINS = " JOIN competency_score s ON s.id = x.score_id "
      + "JOIN developer d ON d.id = s.developer_id JOIN competency c ON c.id = s.competency_id";

  record Page<T>(List<T> items, long total, int page, int size) {
  }

  /** One competency result; {@code experimental} comes from its methodology version. */
  record Result(long scoreId, long developerId, String developer, long competencyId, String competency,
      String evidenceState, BigDecimal proficiency, BigDecimal eci, String insufficientReason, long methodologyId,
      boolean experimental, OffsetDateTime asOf) {
  }

  /** Canonical row: the result plus its publishing run, coverage and the three watermarks. */
  record Current(Result result, long runId, String publicationState, boolean provisional, JsonNode coverage,
      OffsetDateTime sourceWatermark, OffsetDateTime analysisWatermark, OffsetDateTime publishedWatermark) {
  }

  /** The run's derived state and coverage (what failed, which sources are limited) with its scoped results. */
  record RunResults(long runId, String scopeKey, String executionState, String publicationState, boolean provisional,
      JsonNode coverage, Page<Result> results) {
  }

  record Snapshot(long id, long runId, long methodologyId, String scopeFingerprint, OffsetDateTime sourceCutoff,
      JsonNode coverage, OffsetDateTime finalizedAt) {
  }

  private final JdbcClient jdbc;

  PublicationController(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Default management view: the ACTIVE canonical config's latest successfully published profile (PR-F050).
   * Every filter is a single bound value (no IN lists). {@code teamId}: current members today; {@code projectId}:
   * developers with a credited contribution on that GitLab project; {@code asOfFrom}/{@code asOfTo}: inclusive
   * dates of the score's as-of; {@code eciMin}/{@code eciMax}: inclusive ECI band (results without ECI drop out).
   */
  @GetMapping("/profiles/current")
  Page<Current> current(@RequestParam(name = "developerId", required = false) @Positive Long developerId,
      @RequestParam(name = "competencyId", required = false) @Positive Long competencyId,
      @RequestParam(name = "technologyId", required = false) @Positive Long technologyId,
      @RequestParam(name = "projectId", required = false) @Positive Long projectId,
      @RequestParam(name = "teamId", required = false) @Positive Long teamId,
      @RequestParam(name = "asOfFrom", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOfFrom,
      @RequestParam(name = "asOfTo", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOfTo,
      @RequestParam(name = "eciMin", required = false) @DecimalMin("0") @DecimalMax("100") BigDecimal eciMin,
      @RequestParam(name = "eciMax", required = false) @DecimalMin("0") @DecimalMax("100") BigDecimal eciMax,
      @RequestParam(name = "page", defaultValue = "0") @Min(0) @Max(1_000_000) int page,
      @RequestParam(name = "size", defaultValue = "50") @Min(1) @Max(200) int size) {
    if (asOfFrom != null && asOfTo != null && asOfFrom.isAfter(asOfTo)
        || eciMin != null && eciMax != null && eciMin.compareTo(eciMax) > 0) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Range start is after its end");
    }
    StringBuilder where = new StringBuilder(" WHERE g.status = 'ACTIVE'");
    List<Object> params = new ArrayList<>();
    filter(where, params, developerId, " AND x.developer_id = ?");
    filter(where, params, competencyId, " AND x.competency_id = ?");
    filter(where, params, technologyId, " AND c.technology_id = ?");
    filter(where, params, projectId, " AND EXISTS (SELECT 1 FROM contribution_link l JOIN source_object_version v "
        + "ON v.id = l.object_version_id JOIN source_object o ON o.id = v.source_object_id "
        + "WHERE l.developer_id = x.developer_id AND o.project_id = ?)");
    if (teamId != null) {
      where.append(" AND x.developer_id IN (SELECT developer_id FROM team_member WHERE team_id = ? "
          + "AND valid_from <= CURRENT_DATE AND (valid_to IS NULL OR valid_to > CURRENT_DATE))");
      params.add(teamId);
    }
    filter(where, params, asOfFrom == null ? null : asOfFrom.atStartOfDay(), " AND s.as_of >= ?");
    filter(where, params, asOfTo == null ? null : asOfTo.plusDays(1).atStartOfDay(), " AND s.as_of < ?");
    filter(where, params, eciMin, " AND s.eci >= ?");
    filter(where, params, eciMax, " AND s.eci <= ?");
    String joins = " FROM canonical_current_profile x JOIN canonical_profile_config g ON g.id = x.config_id"
        + SCORE_JOINS;
    long total = jdbc.sql("SELECT COUNT(*)" + joins + where).params(params).query(Long.class).single();
    List<Object> paged = new ArrayList<>(params);
    paged.add((long) page * size);
    paged.add(size);
    List<Current> rows = jdbc.sql("SELECT " + SCORE_COLUMNS + ", x.run_id, r.publication_state, x.coverage_json, "
        + "x.source_watermark, x.analysis_watermark, x.published_watermark" + joins
        + " JOIN assessment_run r ON r.id = x.run_id" + where + " ORDER BY x.developer_id, x.competency_id "
        + "OFFSET ? ROWS FETCH NEXT ? ROWS ONLY").params(paged).query((rs, n) -> new Current(result(rs),
            rs.getLong("run_id"), rs.getString("publication_state"),
            !rs.getString("publication_state").equals("FINALIZED"), JSON.readTree(rs.getString("coverage_json")),
            rs.getObject("source_watermark", OffsetDateTime.class),
            rs.getObject("analysis_watermark", OffsetDateTime.class),
            rs.getObject("published_watermark", OffsetDateTime.class))).list();
    Map<Long, Boolean> experimental = experimental(rows.stream().map(Current::result).toList());
    List<Current> items = rows.stream().map(c -> new Current(label(c.result(), experimental), c.runId(),
        c.publicationState(), c.provisional(), c.coverage(), c.sourceWatermark(), c.analysisWatermark(),
        c.publishedWatermark())).toList();
    return new Page<>(items, total, page, size);
  }

  /** A run's own (scoped) results; provisional unless the run SUCCEEDED and was finalized. */
  @GetMapping("/runs/{id}/results")
  RunResults runResults(@PathVariable("id") long id,
      @RequestParam(name = "page", defaultValue = "0") @Min(0) @Max(1_000_000) int page,
      @RequestParam(name = "size", defaultValue = "50") @Min(1) @Max(200) int size) {
    RunStates.Completion done = RunStates.of(jdbc, id); // unknown run: 404
    String[] run = jdbc.sql("SELECT scope_key, publication_state FROM assessment_run WHERE id = ?").param(id)
        .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).single();
    return new RunResults(id, run[0], done.state(), run[1], !run[1].equals("FINALIZED"),
        JSON.readTree(done.coverageJson()), results("scoped_result x", "x.run_id", id, page, size));
  }

  /** Finalized snapshots, newest first. They are insert-only: no update or delete endpoint exists. */
  @GetMapping("/snapshots")
  Page<Snapshot> snapshots(@RequestParam(name = "page", defaultValue = "0") @Min(0) @Max(1_000_000) int page,
      @RequestParam(name = "size", defaultValue = "50") @Min(1) @Max(200) int size) {
    long total = jdbc.sql("SELECT COUNT(*) FROM assessment_snapshot").query(Long.class).single();
    List<Snapshot> items = jdbc.sql("SELECT id, run_id, methodology_version_id, scope_fingerprint, source_cutoff, "
        + "coverage_json, finalized_at FROM assessment_snapshot ORDER BY finalized_at DESC, id DESC "
        + "OFFSET ? ROWS FETCH NEXT ? ROWS ONLY").params((long) page * size, size)
        .query((rs, n) -> new Snapshot(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
            rs.getObject(5, OffsetDateTime.class), JSON.readTree(rs.getString(6)),
            rs.getObject(7, OffsetDateTime.class))).list();
    return new Page<>(items, total, page, size);
  }

  @GetMapping("/snapshots/{id}/results")
  Page<Result> snapshotResults(@PathVariable("id") long id,
      @RequestParam(name = "page", defaultValue = "0") @Min(0) @Max(1_000_000) int page,
      @RequestParam(name = "size", defaultValue = "50") @Min(1) @Max(200) int size) {
    if (jdbc.sql("SELECT COUNT(*) FROM assessment_snapshot WHERE id = ?").param(id).query(Long.class).single() == 0) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown snapshot");
    }
    return results("snapshot_result x", "x.snapshot_id", id, page, size);
  }

  private static void filter(StringBuilder where, List<Object> params, Object value, String condition) {
    if (value != null) {
      where.append(condition);
      params.add(value);
    }
  }

  private Page<Result> results(String table, String key, long id, int page, int size) {
    long total = jdbc.sql("SELECT COUNT(*) FROM " + table + " WHERE " + key + " = ?").param(id).query(Long.class)
        .single();
    List<Result> items = jdbc.sql("SELECT " + SCORE_COLUMNS + " FROM " + table + SCORE_JOINS + " WHERE " + key
        + " = ? ORDER BY s.developer_id, s.competency_id, s.id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY")
        .params(id, (long) page * size, size).query((rs, n) -> result(rs)).list();
    Map<Long, Boolean> experimental = experimental(items);
    return new Page<>(items.stream().map(r -> label(r, experimental)).toList(), total, page, size);
  }

  /** Read with experimental = false; {@link #label} sets it. */
  private static Result result(ResultSet rs) throws SQLException {
    return new Result(rs.getLong("score_id"), rs.getLong("developer_id"), rs.getString("username"),
        rs.getLong("competency_id"), rs.getString("competency"), rs.getString("evidence_state"),
        rs.getBigDecimal("proficiency"), rs.getBigDecimal("eci"),
        JSON.readTree(rs.getString("explanation_json")).path("reason").asString(null),
        rs.getLong("methodology_version_id"), false,
        rs.getObject("as_of", LocalDateTime.class).atOffset(ZoneOffset.UTC));
  }

  /** Experimental flag per methodology of {@code items}, in one query. */
  private Map<Long, Boolean> experimental(List<Result> items) {
    Map<Long, Boolean> experimental = new HashMap<>();
    if (!items.isEmpty()) {
      jdbc.sql("SELECT id, params_json FROM methodology_version WHERE id IN (:ids)")
          .param("ids", items.stream().map(Result::methodologyId).distinct().toList())
          .query(rs -> {
            experimental.put(rs.getLong(1), JSON.readTree(rs.getString(2)).path("experimental").asBoolean());
          });
    }
    return experimental;
  }

  private static Result label(Result r, Map<Long, Boolean> experimental) {
    return new Result(r.scoreId(), r.developerId(), r.developer(), r.competencyId(), r.competency(),
        r.evidenceState(), r.proficiency(), r.eci(), r.insufficientReason(), r.methodologyId(),
        experimental.get(r.methodologyId()), r.asOf());
  }
}
