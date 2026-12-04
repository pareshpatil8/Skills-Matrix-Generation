package com.smg.assessment;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Read-only expected work of a launch (UI-09): what the scope would analyse from what is already collected, and how
 * much of it earlier analysis already covers. It resolves the scope exactly as a launch does but writes nothing, and
 * it scores nothing. shortcut: counts only what is already collected and extracted (the delta a launch collects first
 * is unknown) and the latest extractor version's parts; reuse is any succeeded ANALYZE task of the part, whatever
 * its model or validator version, so it can overstate reuse after such a change. Upgrade when a launch can predict
 * its own collection.
 */
@Component
class RunEstimate {
  /**
   * {@code developers} is null for a dynamic scope (its contributors are frozen after attribution). {@code toAnalyse}
   * is the AI-eligible parts of the scope's collected source versions that no succeeded ANALYZE task covers.
   */
  record Estimate(int projects, Integer developers, long sourceVersions, long aiParts, long reused, long toAnalyse) {
  }

  private static final OffsetDateTime EPOCH = Instant.EPOCH.atOffset(ZoneOffset.UTC);
  private static final String WINDOW = "v.event_time <= :to AND v.event_time >= :from";

  private final JdbcClient jdbc;
  private final Clock clock;

  RunEstimate(JdbcClient jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  Estimate of(Long profileId, Selectors adHoc) {
    Selectors sel = RunService.scope(jdbc, profileId, adHoc).selectors();
    OffsetDateTime to = RunService.cutoff(sel, OffsetDateTime.now(clock));
    OffsetDateTime from = sel.windowFrom(to) == null ? EPOCH : sel.windowFrom(to);
    Set<Long> projects = RunService.projects(jdbc, sel).keySet();
    Integer developers = sel.developers().isEmpty() ? null : RunService.developers(jdbc, sel).size();
    Map<Long, long[]> perProject = new HashMap<>();
    jdbc.sql("SELECT o.project_id, COUNT(*) FROM source_object_version v JOIN source_object o "
        + "ON o.id = v.source_object_id WHERE " + WINDOW + " GROUP BY o.project_id").param("to", to)
        .param("from", from).query(rs -> {
          perProject.put(rs.getLong(1), new long[] {rs.getLong(2), 0, 0});
        });
    jdbc.sql("SELECT o.project_id, COUNT(*), SUM(CASE WHEN EXISTS (SELECT 1 FROM analysis_task t "
        + "WHERE t.task_type = 'ANALYZE' AND t.state = 'SUCCEEDED' "
        + "AND t.compatibility_fingerprint LIKE 'analyze:' || er.id || ':%') THEN 1 ELSE 0 END) "
        + "FROM extraction_result er JOIN source_object_version v ON v.id = er.object_version_id "
        + "JOIN source_object o ON o.id = v.source_object_id WHERE er.decision = 'AI_ELIGIBLE' "
        + "AND er.extractor_version = (SELECT extractor_version FROM extraction_result ORDER BY id DESC "
        + "FETCH FIRST 1 ROWS ONLY) AND " + WINDOW + " GROUP BY o.project_id").param("to", to).param("from", from)
        .query(rs -> {
          long[] c = perProject.get(rs.getLong(1));
          c[1] = rs.getLong(2);
          c[2] = rs.getLong(3);
        });
    long[] total = new long[3];
    perProject.forEach((project, c) -> {
      if (projects.contains(project)) {
        for (int i = 0; i < 3; i++) {
          total[i] += c[i];
        }
      }
    });
    return new Estimate(projects.size(), developers, total[0], total[1], total[2], total[1] - total[2]);
  }
}
