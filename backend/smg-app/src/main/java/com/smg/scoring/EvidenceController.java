package com.smg.scoring;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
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
import tools.jackson.databind.JsonNode;

/**
 * Evidence behind one competency result (DRD §10; PR-F010, F011): the accepted observations that fed the score with
 * validation, exact references, attribution and contribution. Never source text. A reference whose GitLab project or
 * Sonar link was last seen MISSING (deleted or access revoked, DRD §12) still shows, flagged {@code sourceAvailable=false}.
 */
@RestController
@RequestMapping("/api/v1")
class EvidenceController {
  record Reference(String system, String projectRef, String objectExternalId, int revision, String path, int lineFrom,
      int lineTo, boolean sourceAvailable) {
  }

  record Validation(String outcome, String validatorVersion) {
  }

  record Attribution(long developerId, String role, double confidence) {
  }

  record Contribution(String indicator, double amount) {
  }

  record Item(long observationId, String claimType, Validation validation, Attribution attribution,
      List<Reference> references, List<Contribution> contributions) {
  }

  record Evidence(long scoreId, int page, int size, long total, JsonNode rationale, List<Item> items) {
  }

  private record Score(long developerId, String explanationJson) {
  }

  private record Observation(long id, String claimType, String outcome, String validatorVersion) {
  }

  private record Ref(long observationId, String system, String projectRef, String objectExternalId, int revision,
      String path, int lineFrom, int lineTo, String projectStatus) {
  }

  private record Link(long observationId, long developerId, String role, double confidence) {
  }

  private record Part(long observationId, String indicator, double amount) {
  }

  /** Named IN lists of at most {@link #CHUNK} binds, OR-ed (Oracle allows 1000 per list, ORA-01795). */
  record In(String sql, Map<String, List<Long>> params) {
  }

  static final int CHUNK = 500;

  private final JdbcClient jdbc;

  EvidenceController(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @GetMapping("/competency-results/{scoreId}/evidence")
  @PreAuthorize("hasAuthority('VIEW_ASSESSMENTS')")
  Evidence evidence(@PathVariable("scoreId") long scoreId, @RequestParam(name = "page", defaultValue = "0") @Min(0) int page,
      @RequestParam(name = "size", defaultValue = "50") @Min(1) @Max(200) int size) {
    Score score = jdbc.sql("SELECT developer_id, explanation_json FROM competency_score WHERE id = ?").param(scoreId)
        .query(Score.class).optional()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown competency result"));
    JsonNode rationale = Scorer.JSON.readTree(score.explanationJson());
    List<Long> contributions = rationale.path("contributions").valueStream().map(JsonNode::asLong).toList();
    if (contributions.isEmpty()) {
      return new Evidence(scoreId, page, size, 0, rationale, List.of());
    }
    In fed = in("c.id", contributions);
    String from = " FROM competency_contribution c JOIN observation_competency_map m ON m.id = c.map_id WHERE " + fed.sql();
    long total = jdbc.sql("SELECT COUNT(DISTINCT m.observation_id)" + from).params(fed.params()).query(Long.class)
        .single();
    List<Long> ids = jdbc.sql("SELECT DISTINCT m.observation_id" + from + " ORDER BY m.observation_id OFFSET :skip ROWS "
        + "FETCH NEXT :size ROWS ONLY").params(fed.params()).param("skip", (long) page * size)
        .param("size", size).query(Long.class).list();
    if (ids.isEmpty()) {
      return new Evidence(scoreId, page, size, total, rationale, List.of());
    }
    Map<Long, Observation> observations = by(jdbc.sql("SELECT o.id, o.claim_type, v.outcome, v.validator_version "
        + "FROM technical_observation o JOIN claim_validation v ON v.id = "
        + "(SELECT MAX(l.id) FROM claim_validation l WHERE l.observation_id = o.id) WHERE o.id IN (:ids)")
        .param("ids", ids).query(Observation.class).list(), Observation::id);
    Map<Long, List<Ref>> refs = jdbc.sql("SELECT r.observation_id, r.source_system AS system, r.project_ref, "
        + "r.object_external_id, r.revision, r.path, r.line_from, r.line_to, "
        + "COALESCE(g.status, s.status) AS project_status "
        + "FROM evidence_reference r JOIN technical_observation o ON o.id = r.observation_id "
        + "JOIN source_object_version sv ON sv.id = o.object_version_id JOIN source_object so ON so.id = sv.source_object_id "
        + "LEFT JOIN gitlab_project g ON g.id = so.project_id LEFT JOIN sonar_project_link s ON s.id = so.sonar_project_link_id "
        + "WHERE r.observation_id IN (:ids) ORDER BY r.path, r.line_from, r.id").param("ids", ids).query(Ref.class)
        .list().stream().collect(Collectors.groupingBy(Ref::observationId));
    Map<Long, Link> links = by(jdbc.sql("SELECT a.observation_id, a.developer_id, l.role, a.confidence "
        + "FROM observation_attribution a JOIN contribution_link l ON l.id = a.contribution_link_id "
        + "WHERE a.observation_id IN (:ids) AND a.developer_id = :developer").param("ids", ids)
        .param("developer", score.developerId()).query(Link.class).list(), Link::observationId);
    Map<Long, List<Part>> parts = jdbc.sql("SELECT m.observation_id, k.code || '/' || i.code AS indicator, "
        + "c.contribution_value AS amount FROM competency_contribution c "
        + "JOIN observation_competency_map m ON m.id = c.map_id JOIN competency_indicator i ON i.id = m.indicator_id "
        + "JOIN competency k ON k.id = c.competency_id WHERE " + fed.sql() + " AND m.observation_id IN (:ids) "
        + "ORDER BY c.id").params(fed.params()).param("ids", ids).query(Part.class).list().stream()
        .collect(Collectors.groupingBy(Part::observationId));
    List<Item> items = ids.stream().map(id -> {
      Observation o = observations.get(id);
      Link link = links.get(id);
      return new Item(id, o.claimType(), new Validation(o.outcome(), o.validatorVersion()),
          new Attribution(link.developerId(), link.role(), link.confidence()),
          refs.getOrDefault(id, List.of()).stream().map(r -> new Reference(r.system(), r.projectRef(),
              r.objectExternalId(), r.revision(), r.path(), r.lineFrom(), r.lineTo(),
              !r.projectStatus().equals("MISSING"))).toList(),
          parts.get(id).stream().map(p -> new Contribution(p.indicator(), p.amount())).toList());
    }).toList();
    return new Evidence(scoreId, page, size, total, rationale, items);
  }

  static In in(String column, List<Long> values) {
    Map<String, List<Long>> params = new LinkedHashMap<>();
    for (int i = 0; i < values.size(); i += CHUNK) {
      params.put("in" + i, values.subList(i, Math.min(i + CHUNK, values.size())));
    }
    return new In("(" + params.keySet().stream().map(k -> column + " IN (:" + k + ")").collect(Collectors.joining(" OR "))
        + ")", params);
  }

  private static <K, V> Map<K, V> by(List<V> rows, Function<V, K> key) {
    return rows.stream().collect(Collectors.toMap(key, Function.identity()));
  }
}
