package com.smg.scoring;

import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import com.smg.orchestration.TaskHandler;
import com.smg.orchestration.TaskSpec;
import com.smg.publication.Publication;
import com.smg.scoring.Methodology.Rule;
import com.smg.scoring.Scorer.Contribution;
import com.smg.scoring.Scorer.Result;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * SCORE: one task per run and methodology, over the run's frozen scope and window (T23).
 * It waits until the run's other work (collection to analysis) is finished. Maps the scope's scoring-input observations to indicators, then
 * writes contributions, sufficiency results and scores, completes the task (its progress_event) and publishes the run
 * ({@link Publication}) in ONE transaction (data-model transactions 5 and 6). It reads stored observations only and never calls Qwen (invariant 17).
 */
@Component
public class ScoringTask implements TaskHandler {
  public static final String TASK_TYPE = "SCORE";
  static final Duration WAIT = Duration.ofMinutes(1);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  // Scoring input (T19): latest validation VERIFIED/PARTIALLY_SUPPORTED, accepted attribution, not superseded; only
  // the run's frozen projects (a Sonar source by its linked GitLab project) and developers, with the source event
  // inside its window and cutoff.
  // The source id is the source object (so.id): revisions of one merge request are one source, not several.
  private static final String INPUT = "SELECT o.id, o.claim_type, o.facts_json, so.id, a.developer_id, "
      + "a.confidence, v.outcome, sv.event_time FROM technical_observation o "
      + "JOIN observation_attribution a ON a.observation_id = o.id "
      + "JOIN claim_validation v ON v.id = (SELECT MAX(l.id) FROM claim_validation l WHERE l.observation_id = o.id) "
      + "JOIN source_object_version sv ON sv.id = o.object_version_id "
      + "JOIN source_object so ON so.id = sv.source_object_id "
      + "LEFT JOIN sonar_project_link sl ON sl.id = so.sonar_project_link_id "
      + "JOIN assessment_run r ON r.id = ? "
      + "JOIN run_scope_project rp ON rp.run_id = r.id AND rp.project_id = COALESCE(so.project_id, sl.project_id) "
      + "JOIN run_scope_developer rd ON rd.run_id = r.id AND rd.developer_id = a.developer_id "
      + "WHERE v.outcome IN ('VERIFIED', 'PARTIALLY_SUPPORTED') "
      + "AND NOT EXISTS (SELECT 1 FROM technical_observation n WHERE n.supersedes_id = o.id) "
      + "AND sv.event_time <= r.source_cutoff AND (r.window_from IS NULL OR sv.event_time >= r.window_from) "
      + "ORDER BY o.id, a.developer_id";
  private static final String OPEN_WORK = "SELECT COUNT(*) FROM task_subscriber s JOIN analysis_task t "
      + "ON t.id = s.task_id WHERE s.run_id = ? AND s.status = 'ACTIVE' AND t.task_type <> 'SCORE' "
      + "AND t.state NOT IN ('SUCCEEDED', 'FAILED_TERMINAL', 'QUARANTINED', 'CANCELED')";

  // Canonical pairs of frozen members in this taxonomy: an org-wide run must move each one (R6 #1).
  private static final String CANONICAL = "SELECT p.developer_id, p.competency_id, t.code "
      + "FROM canonical_current_profile p JOIN canonical_profile_config g ON g.id = p.config_id "
      + "AND g.status = 'ACTIVE' "
      + "JOIN run_scope_developer rd ON rd.run_id = ? AND rd.developer_id = p.developer_id "
      + "JOIN competency c ON c.id = p.competency_id AND c.taxonomy_version_id = ? "
      + "JOIN technology t ON t.id = c.technology_id ORDER BY p.developer_id, p.competency_id";
  // T46: the newest score of each pair in the scope (any methodology, so an older score never returns to the projection)
  // with its ECI breakdown. A pair whose new result equals it keeps it: no copy, no snapshot churn, no change reason.
  private static final String LATEST = "SELECT s.id, s.developer_id, s.competency_id, s.methodology_version_id, "
      + "s.proficiency, s.eci, s.evidence_state, s.explanation_json, d.code, b.observed_value, b.cap_reason "
      + "FROM competency_score s LEFT JOIN eci_breakdown b ON b.score_id = s.id "
      + "LEFT JOIN eci_dimension d ON d.id = b.dimension_id WHERE s.scope_key = ? AND s.id = (SELECT MAX(x.id) "
      + "FROM competency_score x WHERE x.developer_id = s.developer_id AND x.competency_id = s.competency_id "
      + "AND x.scope_key = s.scope_key)";
  private static final Eci.Result NO_ECI = new Eci.Result(null, Map.of(), Map.of());

  private record Indicator(long id, long competencyId, String technology) {
  }

  private record Key(long developerId, long competencyId) {
  }

  private record Row(long observationId, String claimType, String technology, long sourceId, long developerId,
      double confidence, boolean verified, OffsetDateTime time) {
  }

  /** A stored or new result as compared: methodology, values, explanation (contributions) and ECI breakdown. */
  private record Stored(long id, String head, Map<String, String> breakdown) {
  }

  /** The run's scores (new or kept) and how many of them are INSUFFICIENT. */
  record Scored(List<Long> scoreIds, int insufficient) {
  }

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final TaskEngine engine;
  private final JobService jobs;
  private final Publication publication;
  private final Clock clock;

  ScoringTask(JdbcClient jdbc, PlatformTransactionManager txManager, TaskEngine engine, JobService jobs,
      Publication publication, Clock clock) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txManager);
    this.engine = engine;
    this.jobs = jobs;
    this.publication = publication;
    this.clock = clock;
  }

  /** Subscribes the run to its SCORE task for this methodology, started once {@code dependsOn} are done. */
  public void submit(long runId, long methodologyId, Set<Long> dependsOn) {
    jobs.submitOrAttach(runId, new TaskSpec(TASK_TYPE, "score:" + runId + ":" + methodologyId, 0, dependsOn));
  }

  /** Re-score enqueue for a RESCORE run, in the caller's transaction (methodology activation). */
  void enqueue(long runId, long methodologyId) {
    jobs.attachInTransaction(runId, new TaskSpec(TASK_TYPE, "score:" + runId + ":" + methodologyId, 0, Set.of()));
  }

  @Override
  public String taskType() {
    return TASK_TYPE;
  }

  @Override
  public void run(Lease lease) {
    String[] key = lease.fingerprint().split(":");
    long run = Long.parseLong(key[1]);
    if (jdbc.sql(OPEN_WORK).param(run).query(Long.class).single() > 0) {
      engine.defer(lease, "waiting for the run's analysis", WAIT); // analysis tasks appear after extraction
      return;
    }
    Methodology m = Methodology.load(jdbc, Long.parseLong(key[2]));
    engine.start(lease);
    engine.beginValidation(lease);
    OffsetDateTime asOf = OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS); // as stored, for publication
    tx.executeWithoutResult(s -> {
      Scored scored = score(m, run, asOf);
      engine.complete(lease, "{\"scores\":" + scored.scoreIds().size() + ",\"insufficient\":"
          + scored.insufficient() + "}");
      publication.publish(run, m.id(), asOf, scored.scoreIds()); // after complete: the run state counts it SUCCEEDED
    });
  }

  /** Writes a score for each pair whose result changed and returns every pair's score. */
  Scored score(Methodology m, long run, OffsetDateTime asOf) {
    String scope = jdbc.sql("SELECT scope_key FROM assessment_run WHERE id = ?").param(run).query(String.class)
        .single();
    Map<String, Indicator> indicators = new LinkedHashMap<>();
    Map<Long, Integer> perCompetency = new LinkedHashMap<>();
    jdbc.sql("SELECT c.code || '/' || i.code, i.id, c.id, t.code FROM competency_indicator i "
        + "JOIN competency c ON c.id = i.competency_id JOIN technology t ON t.id = c.technology_id "
        + "WHERE c.taxonomy_version_id = ?").param(m.taxonomyVersionId()).query(rs -> {
          indicators.put(rs.getString(1), new Indicator(rs.getLong(2), rs.getLong(3), rs.getString(4)));
          perCompetency.merge(rs.getLong(3), 1, Integer::sum);
        });
    List<Row> rows = jdbc.sql(INPUT).param(run).query((rs, n) -> new Row(rs.getLong(1),
        rs.getString(2), JSON.readTree(rs.getString(3)).path("technology").asString(), rs.getLong(4), rs.getLong(5),
        rs.getDouble(6), rs.getString(7).equals("VERIFIED"), rs.getObject(8, OffsetDateTime.class))).list();
    Map<Key, List<Contribution>> groups = new LinkedHashMap<>();
    Map<Key, String> technologies = new LinkedHashMap<>();
    for (Row r : rows) {
      Rule rule = m.params().rule(r.claimType(), r.technology()).orElse(null);
      if (rule == null) {
        continue;
      }
      BigDecimal value = BigDecimal.valueOf(rule.weight() * r.confidence()).setScale(3, RoundingMode.HALF_UP);
      for (String code : rule.indicators()) {
        Indicator ind = indicators.get(code);
        if (ind == null) {
          throw new IllegalStateException("mapping rule names unknown indicator " + code);
        }
        Object[] mapKey = {r.observationId(), ind.id(), m.mappingRuleVersion()};
        long mapId = idOf("SELECT id FROM observation_competency_map WHERE observation_id = ? AND indicator_id = ? "
            + "AND mapping_rule_version = ?", mapKey, "INSERT INTO observation_competency_map (observation_id, "
            + "indicator_id, mapping_rule_version) VALUES (?, ?, ?)", mapKey);
        long id = idOf("SELECT id FROM competency_contribution WHERE map_id = ? AND methodology_version_id = ? "
            + "AND developer_id = ?", new Object[] {mapId, m.id(), r.developerId()},
            "INSERT INTO competency_contribution (map_id, methodology_version_id, developer_id, competency_id, contribution_value) "
            + "VALUES (?, ?, ?, ?, ?)", mapId, m.id(), r.developerId(), ind.competencyId(), value);
        Key k = new Key(r.developerId(), ind.competencyId());
        technologies.put(k, ind.technology());
        groups.computeIfAbsent(k, x -> new ArrayList<>()).add(new Contribution(id, r.claimType(), rule.dimension(),
            value.doubleValue(), ind.id(), r.sourceId(), r.verified(), r.confidence(), r.time()));
      }
    }
    Map<String, Long> eciDimensions = new LinkedHashMap<>();
    jdbc.sql("SELECT code, id FROM eci_dimension").query(rs -> {
      eciDimensions.put(rs.getString(1), rs.getLong(2));
    });
    LocalDateTime asOfUtc = LocalDateTime.ofInstant(asOf.toInstant(), ZoneOffset.UTC); // key column: TIMESTAMP, UTC
    Map<Key, Result> results = new LinkedHashMap<>();
    Map<Key, Eci.Result> ecis = new LinkedHashMap<>();
    groups.forEach((k, cs) -> {
      int total = perCompetency.get(k.competencyId());
      results.put(k, Scorer.score(cs, total, technologies.get(k), m.params()));
      ecis.put(k, Eci.score(cs, total, m.params().eci(technologies.get(k)), asOf));
    });
    if (publication.orgWide(run)) { // a canonical pair left without evidence retires as INSUFFICIENT, never as 0
      jdbc.sql(CANONICAL).params(run, m.taxonomyVersionId()).query(rs -> {
        results.putIfAbsent(new Key(rs.getLong(1), rs.getLong(2)), Scorer.none(rs.getString(3), m.params()));
      });
    }
    Map<Key, Stored> latest = new HashMap<>();
    jdbc.sql(LATEST).param(scope).query(rs -> {
      Key k = new Key(rs.getLong(2), rs.getLong(3));
      if (!latest.containsKey(k)) {
        latest.put(k, new Stored(rs.getLong(1), head(rs.getLong(4), rs.getBigDecimal(5), rs.getBigDecimal(6),
            rs.getString(7), rs.getString(8)), new TreeMap<>()));
      }
      if (rs.getString(9) != null) {
        latest.get(k).breakdown().put(rs.getString(9), plain(rs.getBigDecimal(10)) + "/" + rs.getString(11));
      }
    });
    List<Long> ids = new ArrayList<>();
    int insufficient = 0;
    for (Map.Entry<Key, Result> e : results.entrySet()) {
      Key k = e.getKey();
      Result res = e.getValue();
      Eci.Result eci = ecis.getOrDefault(k, NO_ECI);
      insufficient += res.met() ? 0 : 1;
      Map<String, String> breakdown = new TreeMap<>();
      eci.observed().forEach((d, v) -> breakdown.put(d.name(), plain(observed(v)) + "/" + eci.caps().get(d)));
      Stored before = latest.get(k);
      if (before != null && before.head().equals(head(m.id(), res.proficiency(), eci.eci(), res.state(),
          res.scoreJson())) && before.breakdown().equals(breakdown)) {
        ids.add(before.id());
        continue;
      }
      jdbc.sql("INSERT INTO sufficiency_result (scope_key, developer_id, competency_id, methodology_version_id, as_of, "
          + "met, explanation_json) VALUES (?, ?, ?, ?, ?, ?, ?)")
          .params(scope, k.developerId(), k.competencyId(), m.id(), asOfUtc, res.met() ? 1 : 0, res.sufficiencyJson())
          .update();
      KeyHolder scoreId = new GeneratedKeyHolder();
      jdbc.sql("INSERT INTO competency_score (developer_id, competency_id, scope_key, methodology_version_id, as_of, "
          + "proficiency, eci, evidence_state, explanation_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")
          .params(k.developerId(), k.competencyId(), scope, m.id(), asOfUtc, res.proficiency(), eci.eci(), res.state(),
              res.scoreJson())
          .update(scoreId, "id");
      long id = scoreId.getKey().longValue();
      eci.observed().forEach((d, v) -> jdbc.sql("INSERT INTO eci_breakdown (score_id, dimension_id, observed_value, "
          + "cap_reason) VALUES (?, ?, ?, ?)").params(id, eciDimensions.get(d.name()), observed(v), eci.caps().get(d))
          .update());
      ids.add(id);
    }
    return new Scored(ids, insufficient);
  }

  private static BigDecimal observed(double value) {
    return BigDecimal.valueOf(value).setScale(4, RoundingMode.HALF_UP);
  }

  /** Numbers without scale noise (Oracle drops trailing zeros), so equal results compare equal. */
  private static String head(long methodology, BigDecimal proficiency, BigDecimal eci, String state, String json) {
    return methodology + "|" + plain(proficiency) + "|" + plain(eci) + "|" + state + "|" + json;
  }

  private static String plain(BigDecimal value) {
    return value == null ? null : value.stripTrailingZeros().toPlainString();
  }

  /** Id of the row matching the unique key, inserted first when absent (idempotent re-map and re-score). */
  private long idOf(String select, Object[] key, String insert, Object... values) {
    return jdbc.sql(select).params(key).query(Long.class).optional().orElseGet(() -> {
      jdbc.sql(insert).params(values).update();
      return jdbc.sql(select).params(key).query(Long.class).single();
    });
  }
}
