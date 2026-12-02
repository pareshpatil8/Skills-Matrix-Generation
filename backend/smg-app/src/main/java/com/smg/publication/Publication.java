package com.smg.publication;

import com.smg.assessment.RunStates;
import com.smg.assessment.Selectors;
import com.smg.events.Outbox;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Publication of a scored run (CR-08, PR-F029, PR-F030), in the SCORE transaction: data-model transactions 5
 * (projection + scores + progress_event) and 6 (snapshot + all its results) commit together with the scores.
 * <ul>
 * <li>Every run writes its scores as scoped_result rows.</li>
 * <li>A complete (SUCCEEDED or SUCCEEDED_WITH_LIMITATIONS) org-wide run also moves the canonical projection to its
 * newer scores; a narrower scope never touches it (invariant 10).</li>
 * <li>Each canonical replacement records its {@link ChangeReason} (invariant 6). A METHODOLOGY_CHANGE also marks the
 * series break on this run's snapshot (method_comparison_marker, PR-F031); old snapshots stay untouched (AT-13).</li>
 * <li>A complete run gets an insert-only snapshot with its coverage (invariant 5).</li>
 * <li>Only a SUCCEEDED run is FINALIZED. Any other run is PARTIALLY_PUBLISHED, so it is provisional wherever its
 * results appear (PR-F029), until a later run replaces them. A FAILED run publishes nothing.</li>
 * </ul>
 * A second publication of a run is refused by the unique keys of scoped_result and assessment_snapshot.
 */
@Service
public class Publication {
  public static final String EVENT = "PUBLICATION";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private record Run(String scopeJson, String scopeKey, String runType, OffsetDateTime sourceCutoff) {
  }

  private record Config(long id, Integer windowMonths) {
  }

  private record Score(long id, long developerId, long competencyId) {
  }

  private record Previous(long scoreId, OffsetDateTime sourceWatermark) {
  }

  private record Head(long methodologyVersionId, String scopeKey, String explanationJson) {
  }

  /** Bind-list size per IN list (Oracle allows 1000, ORA-01795). */
  static final int CHUNK = 500;
  private static final String OBSERVATIONS = "SELECT m.observation_id, "
      + "CASE WHEN o.supersedes_id IS NULL THEN 0 ELSE 1 END, "
      + "CASE WHEN EXISTS (SELECT 1 FROM technical_observation n WHERE n.supersedes_id = o.id) THEN 1 ELSE 0 END, "
      + "sv.event_time, CASE WHEN so.sonar_project_link_id IS NULL THEN 0 ELSE 1 END "
      + "FROM competency_contribution c JOIN observation_competency_map m ON m.id = c.map_id "
      + "JOIN technical_observation o ON o.id = m.observation_id "
      + "JOIN source_object_version sv ON sv.id = o.object_version_id "
      + "JOIN source_object so ON so.id = sv.source_object_id WHERE c.id IN (:ids)";

  private final JdbcClient jdbc;
  private final Outbox outbox;
  private final Clock clock;

  Publication(DataSource dataSource, Clock clock) {
    this.jdbc = JdbcClient.create(dataSource);
    this.outbox = new Outbox(dataSource);
    this.clock = clock;
  }

  /**
   * Publishes the scores written for {@code runId} under {@code methodologyId} at {@code asOf} (UTC, as stored). Must
   * run in the caller's transaction, after the SCORE task completed in it: the run state is derived from its tasks.
   */
  public void publish(long runId, long methodologyId, OffsetDateTime asOf) {
    RunStates.Completion done = RunStates.of(jdbc, runId);
    OffsetDateTime now = OffsetDateTime.now(clock);
    if (done.state().equals("FAILED")) { // none of the run's work succeeded: nothing to publish
      outbox.publishRun(runId, EVENT, event("UNPUBLISHED", done, 0), now);
      return;
    }
    Run run = run(runId);
    List<Score> scores = jdbc.sql("SELECT id, developer_id, competency_id FROM competency_score WHERE scope_key = ? "
        + "AND methodology_version_id = ? AND as_of = ? ORDER BY id")
        .params(run.scopeKey(), methodologyId, LocalDateTime.ofInstant(asOf.toInstant(), ZoneOffset.UTC))
        .query(Score.class).list();
    scores.forEach(s -> jdbc.sql("INSERT INTO scoped_result (run_id, score_id) VALUES (?, ?)").params(runId, s.id())
        .update());
    if (done.complete()) {
      Optional<Config> config = canonical(run);
      Set<Long> oldMethods = new TreeSet<>();
      config.ifPresent(c -> scores.forEach(s -> project(c.id(), s, runId, done, run.sourceCutoff(), asOf, now)
          .ifPresent(oldMethods::add)));
      KeyHolder key = new GeneratedKeyHolder();
      jdbc.sql("INSERT INTO assessment_snapshot (run_id, methodology_version_id, scope_fingerprint, source_cutoff, "
          + "coverage_json, finalized_at, canonical) VALUES (?, ?, ?, ?, ?, ?, ?)")
          .params(runId, methodologyId, run.scopeKey(), run.sourceCutoff(), done.coverageJson(), now,
              config.isPresent() ? 1 : 0)
          .update(key, "id");
      long snapshot = key.getKey().longValue();
      jdbc.sql("INSERT INTO snapshot_result (snapshot_id, score_id) SELECT ?, score_id FROM scoped_result "
          + "WHERE run_id = ?").params(snapshot, runId).update();
      oldMethods.forEach(old -> jdbc.sql("INSERT INTO method_comparison_marker (snapshot_id, old_methodology_id, "
          + "new_methodology_id) VALUES (?, ?, ?)").params(snapshot, old, methodologyId).update());
    }
    String publication = done.state().equals("SUCCEEDED") ? "FINALIZED" : "PARTIALLY_PUBLISHED";
    jdbc.sql("UPDATE assessment_run SET publication_state = ? WHERE id = ?").params(publication, runId).update();
    outbox.publishRun(runId, EVENT, event(publication, done, scores.size()), now);
  }

  private static String event(String publication, RunStates.Completion done, int results) {
    return "{\"publicationState\":\"" + publication + "\",\"executionState\":\"" + done.state() + "\",\"results\":"
        + results + "}";
  }

  /** Whether a complete publication of {@code runId} moves the canonical projection (see {@link #canonical}). */
  public boolean orgWide(long runId) {
    return canonical(run(runId)).isPresent();
  }

  private Run run(long runId) {
    return jdbc.sql("SELECT scope_json, scope_key, run_type, source_cutoff FROM assessment_run WHERE id = ?")
        .param(runId).query(Run.class).single();
  }

  /** The ACTIVE config when the run's scope is org-wide under it. */
  private Optional<Config> canonical(Run run) {
    return jdbc.sql("SELECT id, window_months FROM canonical_profile_config WHERE status = 'ACTIVE'")
        .query(Config.class).optional().filter(c -> orgWide(run, c));
  }

  /** Unrestricted scope (every ACTIVE project and developer, no exclusions) with the config's window. */
  private static boolean orgWide(Run run, Config config) {
    Selectors s = JSON.readValue(run.scopeJson(), Selectors.class);
    return !run.runType().equals("TARGETED_DELTA") && s.groups().isEmpty() && s.projects().isEmpty()
        && s.developers().isEmpty() && s.excludeProjects().isEmpty() && s.excludeDevelopers().isEmpty()
        && s.from() == null && Objects.equals(s.months(), config.windowMonths());
  }

  /**
   * Moves the projection row to {@code s} unless it already holds a newer analysis, recording the change reason.
   * Returns the replaced score's methodology when the reason is METHODOLOGY_CHANGE.
   */
  private Optional<Long> project(long configId, Score s, long runId, RunStates.Completion done, OffsetDateTime cutoff,
      OffsetDateTime asOf, OffsetDateTime now) {
    String coverage = done.coverageJson();
    Optional<Previous> previous = jdbc.sql("SELECT score_id, source_watermark FROM canonical_current_profile "
        + "WHERE config_id = ? AND developer_id = ? AND competency_id = ? FOR UPDATE") // concurrent runs queue here
        .params(configId, s.developerId(), s.competencyId()).query(Previous.class).optional();
    if (previous.isEmpty()) { // 0 rows inserted: a concurrent first publication committed after our lock found
      // nothing; its row is lockable now, so take the locked update path
      return jdbc.sql("INSERT INTO canonical_current_profile (config_id, developer_id, competency_id, score_id, "
          + "run_id, coverage_json, source_watermark, analysis_watermark, published_watermark) SELECT ?, ?, ?, ?, ?, ?, ?, ?, ? "
          + "FROM dual WHERE NOT EXISTS (SELECT 1 FROM canonical_current_profile WHERE config_id = ? "
          + "AND developer_id = ? AND competency_id = ?)")
          .params(configId, s.developerId(), s.competencyId(), s.id(), runId, coverage, cutoff, asOf, now, configId,
              s.developerId(), s.competencyId())
          .update() == 1 ? Optional.empty() : project(configId, s, runId, done, cutoff, asOf, now);
    }
    Previous p = previous.get();
    if (jdbc.sql("UPDATE canonical_current_profile SET score_id = ?, run_id = ?, coverage_json = ?, "
        + "source_watermark = ?, analysis_watermark = ?, published_watermark = ? WHERE config_id = ? "
        + "AND developer_id = ? AND competency_id = ? AND analysis_watermark <= ?")
        .params(s.id(), runId, coverage, cutoff, asOf, now, configId, s.developerId(), s.competencyId(), asOf)
        .update() == 0) {
      return Optional.empty();
    }
    ChangeReason.Side from = side(p.scoreId());
    String reason = ChangeReason.of(from, side(s.id()), p.sourceWatermark());
    jdbc.sql("INSERT INTO score_change_reason (from_score_id, to_score_id, reason, created_at) VALUES (?, ?, ?, ?)")
        .params(p.scoreId(), s.id(), reason, now).update();
    return reason.equals("METHODOLOGY_CHANGE") ? Optional.of(from.methodologyId()) : Optional.empty();
  }

  /** A score's methodology, scope key and the observations behind its contributions. */
  private ChangeReason.Side side(long scoreId) {
    Head head = jdbc.sql("SELECT methodology_version_id, scope_key, explanation_json FROM competency_score WHERE id = ?")
        .param(scoreId).query(Head.class).single();
    List<Long> ids = JSON.readTree(head.explanationJson()).path("contributions").valueStream().map(JsonNode::asLong)
        .toList();
    Map<Long, ChangeReason.Obs> observations = new HashMap<>();
    for (int i = 0; i < ids.size(); i += CHUNK) {
      jdbc.sql(OBSERVATIONS).param("ids", ids.subList(i, Math.min(i + CHUNK, ids.size()))).query(rs -> {
        observations.put(rs.getLong(1), new ChangeReason.Obs(rs.getInt(2) == 1, rs.getInt(3) == 1,
            rs.getObject(4, OffsetDateTime.class), rs.getInt(5) == 1));
      });
    }
    return new ChangeReason.Side(head.methodologyVersionId(), head.scopeKey(), observations);
  }
}
