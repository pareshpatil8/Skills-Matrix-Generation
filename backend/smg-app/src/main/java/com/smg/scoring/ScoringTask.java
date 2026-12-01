package com.smg.scoring;

import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import com.smg.orchestration.TaskHandler;
import com.smg.orchestration.TaskSpec;
import com.smg.scoring.Methodology.Rule;
import com.smg.scoring.Scorer.Contribution;
import com.smg.scoring.Scorer.Result;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * SCORE: one task per run, methodology and scope. Maps the scope's scoring-input observations to indicators, then
 * writes contributions, sufficiency results and scores and completes the task (its progress_event) in ONE transaction
 * (data-model transaction 5). It reads stored observations only and never calls Qwen (invariant 17).
 */
@Component
public class ScoringTask implements TaskHandler {
  public static final String TASK_TYPE = "SCORE";
  /** ORG: every project; PROJECT:id: one GitLab project. Different scopes give separate scores (invariant 10). */
  static final Pattern SCOPE = Pattern.compile("ORG|PROJECT:[1-9]\\d{0,17}");
  private static final JsonMapper JSON = JsonMapper.builder().build();
  // Scoring input (T19): latest validation VERIFIED/PARTIALLY_SUPPORTED, accepted attribution, not superseded.
  private static final String INPUT = "SELECT o.id, o.claim_type, o.facts_json, o.object_version_id, a.developer_id, "
      + "a.confidence, v.outcome, sv.event_time FROM technical_observation o "
      + "JOIN observation_attribution a ON a.observation_id = o.id "
      + "JOIN claim_validation v ON v.id = (SELECT MAX(l.id) FROM claim_validation l WHERE l.observation_id = o.id) "
      + "JOIN source_object_version sv ON sv.id = o.object_version_id "
      + "JOIN source_object so ON so.id = sv.source_object_id "
      + "WHERE v.outcome IN ('VERIFIED', 'PARTIALLY_SUPPORTED') "
      + "AND NOT EXISTS (SELECT 1 FROM technical_observation n WHERE n.supersedes_id = o.id) "
      + "AND (? = 0 OR so.project_id = ?) ORDER BY o.id, a.developer_id";

  private record Indicator(long id, long competencyId, String technology) {
  }

  private record Key(long developerId, long competencyId) {
  }

  private record Row(long observationId, String claimType, String technology, long sourceId, long developerId,
      double confidence, boolean verified, OffsetDateTime time) {
  }

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final TaskEngine engine;
  private final JobService jobs;
  private final Clock clock;

  ScoringTask(JdbcClient jdbc, PlatformTransactionManager txManager, TaskEngine engine, JobService jobs, Clock clock) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txManager);
    this.engine = engine;
    this.jobs = jobs;
    this.clock = clock;
  }

  /** Subscribes the run to its SCORE task for this methodology and scope. */
  public void submit(long runId, long methodologyId, String scopeKey) {
    if (!SCOPE.matcher(scopeKey).matches()) {
      throw new IllegalArgumentException("scope must be ORG or PROJECT:<id>");
    }
    jobs.submitOrAttach(runId, spec(runId, methodologyId, scopeKey));
  }

  /** Re-score enqueue for an existing run, in the caller's transaction (methodology activation). */
  void enqueue(long runId, long methodologyId, String scopeKey) {
    jobs.attachInTransaction(runId, spec(runId, methodologyId, scopeKey));
  }

  private static TaskSpec spec(long runId, long methodologyId, String scopeKey) {
    return new TaskSpec(TASK_TYPE, "score:" + runId + ":" + methodologyId + ":" + scopeKey, 0, Set.of());
  }

  @Override
  public String taskType() {
    return TASK_TYPE;
  }

  @Override
  public void run(Lease lease) {
    String[] key = lease.fingerprint().split(":", 4);
    Methodology m = Methodology.load(jdbc, Long.parseLong(key[2]));
    String scope = key[3];
    engine.start(lease);
    engine.beginValidation(lease);
    tx.executeWithoutResult(s -> {
      int[] counts = score(m, scope, OffsetDateTime.now(clock));
      engine.complete(lease, "{\"scores\":" + counts[0] + ",\"insufficient\":" + counts[1] + "}");
    });
  }

  /** Returns {scores written, of which INSUFFICIENT}. */
  int[] score(Methodology m, String scope, OffsetDateTime asOf) {
    Map<String, Indicator> indicators = new LinkedHashMap<>();
    Map<Long, Integer> perCompetency = new LinkedHashMap<>();
    jdbc.sql("SELECT c.code || '/' || i.code, i.id, c.id, t.code FROM competency_indicator i "
        + "JOIN competency c ON c.id = i.competency_id JOIN technology t ON t.id = c.technology_id "
        + "WHERE c.taxonomy_version_id = ?").param(m.taxonomyVersionId()).query(rs -> {
          indicators.put(rs.getString(1), new Indicator(rs.getLong(2), rs.getLong(3), rs.getString(4)));
          perCompetency.merge(rs.getLong(3), 1, Integer::sum);
        });
    long project = scope.equals("ORG") ? 0 : Long.parseLong(scope.substring("PROJECT:".length()));
    List<Row> rows = jdbc.sql(INPUT).params(project, project).query((rs, n) -> new Row(rs.getLong(1),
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
    int insufficient = 0;
    for (Map.Entry<Key, List<Contribution>> g : groups.entrySet()) {
      Key k = g.getKey();
      int total = perCompetency.get(k.competencyId());
      Result res = Scorer.score(g.getValue(), total, technologies.get(k), m.params());
      Eci.Result eci = Eci.score(g.getValue(), total, m.params().eci(technologies.get(k)), asOf);
      jdbc.sql("INSERT INTO sufficiency_result (scope_key, developer_id, competency_id, methodology_version_id, as_of, "
          + "met, explanation_json) VALUES (?, ?, ?, ?, ?, ?, ?)")
          .params(scope, k.developerId(), k.competencyId(), m.id(), asOf, res.met() ? 1 : 0, res.sufficiencyJson())
          .update();
      KeyHolder scoreId = new GeneratedKeyHolder();
      jdbc.sql("INSERT INTO competency_score (developer_id, competency_id, scope_key, methodology_version_id, as_of, "
          + "proficiency, eci, evidence_state, explanation_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")
          .params(k.developerId(), k.competencyId(), scope, m.id(), asOf, res.proficiency(), eci.eci(), res.state(),
              res.scoreJson())
          .update(scoreId, "id");
      eci.observed().forEach((d, v) -> jdbc.sql("INSERT INTO eci_breakdown (score_id, dimension_id, observed_value, "
          + "cap_reason) VALUES (?, ?, ?, ?)").params(scoreId.getKey().longValue(), eciDimensions.get(d.name()),
              BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP), eci.caps().get(d)).update());
      insufficient += res.met() ? 0 : 1;
    }
    return new int[] {groups.size(), insufficient};
  }

  /** Id of the row matching the unique key, inserted first when absent (idempotent re-map and re-score). */
  private long idOf(String select, Object[] key, String insert, Object... values) {
    return jdbc.sql(select).params(key).query(Long.class).optional().orElseGet(() -> {
      jdbc.sql(insert).params(values).update();
      return jdbc.sql(select).params(key).query(Long.class).single();
    });
  }
}
