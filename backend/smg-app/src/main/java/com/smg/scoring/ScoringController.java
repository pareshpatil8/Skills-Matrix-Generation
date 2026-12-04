package com.smg.scoring;

import jakarta.validation.Valid;
import com.smg.scoring.LevelDescriptors.LevelDescriptor;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Score explanations (PR-F024, PR-F026) and the methodology lifecycle (PR-F041). */
@RestController
@RequestMapping("/api/v1")
class ScoringController {
  record EciRow(String dimension, BigDecimal observedValue, double weight, String capReason) {
  }

  /** PR-F041: reference to the sampled-validation evidence reviewed before approval. */
  record Approval(@NotBlank @Size(max = 500) String sampleReviewRef) {
  }

  record Rejection(@NotBlank @Size(max = 1000) String rationale) {
  }

  /** UI-13: a new DRAFT copied from {@code sourceId}. */
  record Draft(@Positive long sourceId, @NotBlank @Size(max = 100) String name) {
  }

  /** PR-F057: a complete replacement set of level descriptors (bounded: 11 per technology set). */
  record Levels(@NotNull @Size(max = 1100) List<@Valid LevelDescriptor> levels) {
  }

  record Version(long id, String name, String status, long taxonomyVersionId, String mappingRuleVersion,
      OffsetDateTime activatedAt) {
  }

  record Decision(String decision, String approver, OffsetDateTime decidedAt, String rationale,
      String sampleReviewRef) {
  }

  record Detail(Version version, JsonNode params, List<Decision> decisions, List<LevelDescriptor> levels) {
  }

  record Method(long id, String name, String status, boolean experimental) {
  }

  /** Path, lines and revision only: source text is never returned. */
  record EvidenceRef(long observationId, String projectRef, String objectExternalId, int revision, String path,
      int lineFrom, int lineTo) {
  }

  record Explanation(long scoreId, long developerId, String competency, String scopeKey, OffsetDateTime asOf,
      String evidenceState, BigDecimal proficiency, String insufficientReason, JsonNode proficiencyBreakdown,
      BigDecimal eci, List<EciRow> eciBreakdown, Method methodology, List<EvidenceRef> evidence,
      LevelDescriptor level) {
  }

  private record Score(long id, long developerId, String competency, String scopeKey, LocalDateTime asOf,
      String evidenceState, BigDecimal proficiency, BigDecimal eci, String explanationJson, long methodologyId,
      String methodologyName, String methodologyStatus) {
  }

  private final JdbcClient jdbc;
  private final MethodologyService methodologies;

  ScoringController(JdbcClient jdbc, MethodologyService methodologies) {
    this.jdbc = jdbc;
    this.methodologies = methodologies;
  }

  @GetMapping("/competency-results/{scoreId}/explanation")
  @PreAuthorize("hasAuthority('VIEW_ASSESSMENTS')")
  Explanation explanation(@PathVariable("scoreId") long scoreId) {
    Score s = jdbc.sql("SELECT s.id, s.developer_id, c.code AS competency, s.scope_key, s.as_of, s.evidence_state, "
        + "s.proficiency, s.eci, s.explanation_json, m.id AS methodology_id, m.name AS methodology_name, "
        + "m.status AS methodology_status FROM competency_score s JOIN competency c ON c.id = s.competency_id "
        + "JOIN methodology_version m ON m.id = s.methodology_version_id WHERE s.id = ?").param(scoreId)
        .query(Score.class).optional()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown competency result"));
    JsonNode breakdown = Scorer.JSON.readTree(s.explanationJson());
    Methodology.Params params = Methodology.load(jdbc, s.methodologyId()).params();
    Map<Methodology.EciDimension, Double> weights = params.eci(breakdown.path("technology").asString()).weights();
    List<EciRow> eci = jdbc.sql("SELECT d.code, b.observed_value, b.cap_reason FROM eci_breakdown b "
        + "JOIN eci_dimension d ON d.id = b.dimension_id WHERE b.score_id = ? ORDER BY d.id").param(scoreId)
        .query((rs, n) -> new EciRow(rs.getString(1), rs.getBigDecimal(2),
            weights.getOrDefault(Methodology.EciDimension.valueOf(rs.getString(1)), 0.0), rs.getString(3)))
        .list();
    List<Long> contributions = breakdown.path("contributions").valueStream().map(JsonNode::asLong).toList();
    List<EvidenceRef> evidence = jdbc.sql("SELECT DISTINCT r.observation_id, r.project_ref, r.object_external_id, "
        + "r.revision, r.path, r.line_from, r.line_to FROM competency_contribution c "
        + "JOIN observation_competency_map m ON m.id = c.map_id "
        + "JOIN evidence_reference r ON r.observation_id = m.observation_id WHERE c.id IN (:ids) "
        + "ORDER BY r.observation_id, r.path, r.line_from").param("ids", contributions).query(EvidenceRef.class)
        .list();
    LevelDescriptor level = LevelDescriptors.applicable(LevelDescriptors.load(jdbc, s.methodologyId()),
        breakdown.path("technology").asString(), s.proficiency()).orElse(null);
    return new Explanation(s.id(), s.developerId(), s.competency(), s.scopeKey(), s.asOf().atOffset(ZoneOffset.UTC), s.evidenceState(),
        s.proficiency(), breakdown.path("reason").asString(null), breakdown, s.eci(), eci,
        new Method(s.methodologyId(), s.methodologyName(), s.methodologyStatus(), params.experimental()), evidence,
        level);
  }

  /** Names and states only, so pilot reviewers (UI-17) can pick a version too. */
  @GetMapping("/methodologies")
  @PreAuthorize("hasAnyAuthority('MANAGE_METHODOLOGY', 'APPROVE_METHODOLOGY', 'VIEW_ASSESSMENTS')")
  List<Version> methodologies() {
    return jdbc.sql(VERSIONS + "ORDER BY id DESC").query(Version.class).list();
  }

  private static final String VERSIONS = "SELECT id, name, status, taxonomy_version_id, mapping_rule_version, "
      + "activated_at FROM methodology_version ";

  @GetMapping("/methodologies/{id}")
  @PreAuthorize("hasAnyAuthority('MANAGE_METHODOLOGY', 'APPROVE_METHODOLOGY')")
  Detail methodology(@PathVariable("id") long id) {
    Version v = jdbc.sql(VERSIONS + "WHERE id = ?").param(id).query(Version.class).optional()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown methodology version"));
    String params = jdbc.sql("SELECT params_json FROM methodology_version WHERE id = ?").param(id)
        .query(String.class).single();
    List<Decision> decisions = jdbc.sql("SELECT a.decision, u.username AS approver, a.decided_at, a.rationale, "
        + "a.sample_review_ref FROM method_approval a JOIN app_user u ON u.id = a.approver "
        + "WHERE a.methodology_version_id = ? ORDER BY a.id").param(id).query(Decision.class).list();
    return new Detail(v, Scorer.JSON.readTree(params), decisions, LevelDescriptors.load(jdbc, id));
  }

  @PostMapping("/methodologies")
  @PreAuthorize("hasAuthority('MANAGE_METHODOLOGY')")
  ResponseEntity<Map<String, Long>> draft(@Valid @RequestBody Draft body, Authentication auth) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(Map.of("id", methodologies.draft(body.sourceId(), body.name(), auth.getName())));
  }

  @PutMapping("/methodologies/{id}/params")
  @PreAuthorize("hasAuthority('MANAGE_METHODOLOGY')")
  ResponseEntity<Void> edit(@PathVariable("id") long id, @RequestBody ObjectNode params, Authentication auth) {
    methodologies.edit(id, params.toString(), auth.getName());
    return ResponseEntity.noContent().build();
  }

  @PutMapping("/methodologies/{id}/levels")
  @PreAuthorize("hasAuthority('MANAGE_METHODOLOGY')")
  ResponseEntity<Void> editLevels(@PathVariable("id") long id, @Valid @RequestBody Levels body, Authentication auth) {
    methodologies.editLevels(id, body.levels(), auth.getName());
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/methodologies/{id}/submit")
  @PreAuthorize("hasAuthority('MANAGE_METHODOLOGY')")
  ResponseEntity<Void> submit(@PathVariable("id") long id, Authentication auth) {
    methodologies.submit(id, auth.getName());
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/methodologies/{id}/approve")
  @PreAuthorize("hasAuthority('APPROVE_METHODOLOGY')")
  Map<String, Integer> approve(@PathVariable("id") long id, @Valid @RequestBody Approval body, Authentication auth) {
    return Map.of("rescoreTasks", methodologies.approve(id, auth.getName(), body.sampleReviewRef()));
  }

  @PostMapping("/methodologies/{id}/reject")
  @PreAuthorize("hasAuthority('APPROVE_METHODOLOGY')")
  ResponseEntity<Void> reject(@PathVariable("id") long id, @Valid @RequestBody Rejection body, Authentication auth) {
    methodologies.reject(id, auth.getName(), body.rationale());
    return ResponseEntity.noContent().build();
  }
}
