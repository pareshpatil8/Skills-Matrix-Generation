package com.smg.publication;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Progression of one developer in one competency across finalized snapshots, oldest first (PR-F031): values, change
 * reasons, methodology breaks and the link to each result's evidence. One series only: the canonical snapshots by
 * default, or one scope's ({@code scopeKey}). A break marks every point whose methodology differs from the point
 * before it (the previous page's last point included). Three queries per page, no N+1.
 */
@RestController
@RequestMapping("/api/v1")
@PreAuthorize("hasAuthority('VIEW_ASSESSMENTS')")
class ProgressionController {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  record Change(long fromScoreId, String reason) {
  }

  record MethodologyBreak(long oldMethodologyId, long newMethodologyId) {
  }

  record Point(long snapshotId, long runId, OffsetDateTime finalizedAt, boolean provisional, long scoreId,
      String evidenceState, BigDecimal proficiency, BigDecimal eci, String insufficientReason, long methodologyId,
      String scopeKey, OffsetDateTime asOf, List<Change> changes, List<MethodologyBreak> methodologyBreaks,
      String evidence) {
  }

  private record Reason(long toScoreId, long fromScoreId, String reason) {
  }

  private final JdbcClient jdbc;

  ProgressionController(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @GetMapping("/developers/{id}/progression")
  PublicationController.Page<Point> progression(@PathVariable("id") long id,
      @RequestParam("competencyId") @Positive long competencyId,
      @RequestParam(name = "scopeKey", required = false) @Size(min = 1, max = 100) String scopeKey,
      @RequestParam(name = "page", defaultValue = "0") @Min(0) @Max(1_000_000) int page,
      @RequestParam(name = "size", defaultValue = "50") @Min(1) @Max(200) int size) {
    if (jdbc.sql("SELECT COUNT(*) FROM developer WHERE id = ?").param(id).query(Long.class).single() == 0) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown developer");
    }
    String from = " FROM snapshot_result x JOIN assessment_snapshot n ON n.id = x.snapshot_id "
        + "JOIN competency_score s ON s.id = x.score_id WHERE s.developer_id = ? AND s.competency_id = ? AND "
        + (scopeKey == null ? "n.canonical = ?" : "s.scope_key = ?");
    Object series = scopeKey == null ? 1 : scopeKey;
    long total = jdbc.sql("SELECT COUNT(*)" + from).params(id, competencyId, series).query(Long.class).single();
    int lead = page > 0 ? 1 : 0; // the previous page's last point, to compare methodologies across the page edge
    List<Point> rows = jdbc.sql("SELECT n.id, n.run_id, n.finalized_at, r.publication_state, s.id, s.evidence_state, "
        + "s.proficiency, s.eci, s.explanation_json, s.methodology_version_id, s.scope_key, s.as_of"
        + from.replace(" WHERE", " JOIN assessment_run r ON r.id = n.run_id WHERE")
        + " ORDER BY n.finalized_at, n.id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY")
        .params(id, competencyId, series, (long) page * size - lead, size + lead)
        .query((rs, n) -> new Point(rs.getLong(1), rs.getLong(2), rs.getObject(3, OffsetDateTime.class),
            !rs.getString(4).equals("FINALIZED"), rs.getLong(5), rs.getString(6), rs.getBigDecimal(7),
            rs.getBigDecimal(8), JSON.readTree(rs.getString(9)).path("reason").asString(null), rs.getLong(10),
            rs.getString(11), rs.getObject(12, LocalDateTime.class).atOffset(ZoneOffset.UTC), List.of(), List.of(),
            "/api/v1/competency-results/" + rs.getLong(5) + "/evidence"))
        .list();
    List<Point> points = rows.subList(Math.min(lead, rows.size()), rows.size());
    if (points.isEmpty()) {
      return new PublicationController.Page<>(points, total, page, size);
    }
    Map<Long, List<Change>> changes = jdbc.sql("SELECT to_score_id, from_score_id, reason FROM score_change_reason "
        + "WHERE to_score_id IN (:ids) ORDER BY id").param("ids", points.stream().map(Point::scoreId).toList())
        .query(Reason.class).list().stream().collect(Collectors.groupingBy(Reason::toScoreId,
            Collectors.mapping(r -> new Change(r.fromScoreId(), r.reason()), Collectors.toList())));
    List<Point> items = new ArrayList<>();
    for (int i = lead; i < rows.size(); i++) {
      Point p = rows.get(i);
      long before = i == 0 ? p.methodologyId() : rows.get(i - 1).methodologyId();
      items.add(new Point(p.snapshotId(), p.runId(), p.finalizedAt(), p.provisional(), p.scoreId(), p.evidenceState(),
          p.proficiency(), p.eci(), p.insufficientReason(), p.methodologyId(), p.scopeKey(), p.asOf(),
          changes.getOrDefault(p.scoreId(), List.of()), before == p.methodologyId() ? List.of()
              : List.of(new MethodologyBreak(before, p.methodologyId())), p.evidence()));
    }
    return new PublicationController.Page<>(items, total, page, size);
  }
}
