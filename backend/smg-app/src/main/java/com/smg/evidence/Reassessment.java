package com.smg.evidence;

import com.smg.ai.QwenService;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import tools.jackson.databind.json.JsonMapper;

/**
 * When the primary is available again, queues a primary-only re-analysis of the parts behind current observations the
 * fallback produced that are uncertain, complex or high-impact (selective; DRD §7.3 [C], FAT-08). Nothing is updated in
 * place: an accepted new finding is appended and supersedes the old one (supersedes_id), both rows and their model
 * configs stay. A part is queued once; parts of a flagged version are re-run together.
 */
public class Reassessment {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final JdbcClient jdbc;
  private final QwenService primary;
  private final EvidenceAnalysisTask analysis;
  private final ReassessProperties rule;

  public Reassessment(JdbcClient jdbc, QwenService primary, EvidenceAnalysisTask analysis, ReassessProperties rule) {
    this.jdbc = jdbc;
    this.primary = primary;
    this.analysis = analysis;
    this.rule = rule;
  }

  /** Number of re-analyses newly queued. */
  @Scheduled(fixedDelayString = "${smg.ai.reassess.interval:PT1M}")
  public int enqueue() {
    if (!primary.available()) {
      return 0;
    }
    int queued = 0;
    for (long resultId : flagged()) {
      if (analysis.reanalyse(resultId)) {
        queued++;
      }
    }
    return queued;
  }

  private record Row(long resultId, String claimType, String factsJson, int spanLines) {}

  private Set<Long> flagged() {
    return jdbc.sql("SELECT r.id, o.claim_type, o.facts_json, e.line_to - e.line_from + 1 FROM technical_observation o "
        + "JOIN evidence_reference e ON e.observation_id = o.id "
        + "JOIN extraction_result r ON r.object_version_id = o.object_version_id "
        + "AND r.extractor_version = o.extractor_version AND r.decision = 'AI_ELIGIBLE' "
        + "WHERE o.model_config_id IN (SELECT model_config_id FROM task_attempt WHERE attempt_mode = 'FALLBACK') "
        + "AND NOT EXISTS (SELECT 1 FROM technical_observation n WHERE n.supersedes_id = o.id)")
        .query((rs, n) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4))).list().stream()
        .filter(this::uncertainComplexOrHighImpact).map(Row::resultId).collect(Collectors.toCollection(TreeSet::new));
  }

  private boolean uncertainComplexOrHighImpact(Row row) {
    return JSON.readTree(row.factsJson()).path("confidence").asDouble() < rule.confidenceBelow()
        || row.spanLines() >= rule.minSpanLines() || rule.claimTypes().contains(row.claimType());
  }
}
