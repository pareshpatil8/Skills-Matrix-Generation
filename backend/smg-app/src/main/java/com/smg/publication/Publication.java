package com.smg.publication;

import com.smg.assessment.RunStates;
import com.smg.assessment.Selectors;
import com.smg.events.Outbox;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Publication of a scored run (CR-08, PR-F029, PR-F030), in the SCORE transaction: data-model transactions 5
 * (projection + scores + progress_event) and 6 (snapshot + all its results) commit together with the scores.
 * <ul>
 * <li>Every run writes its scores as scoped_result rows.</li>
 * <li>A complete (SUCCEEDED or SUCCEEDED_WITH_LIMITATIONS) org-wide run also moves the canonical projection to its
 * newer scores; a narrower scope never touches it (invariant 10).</li>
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
    Run run = jdbc.sql("SELECT scope_json, scope_key, run_type, source_cutoff FROM assessment_run WHERE id = ?")
        .param(runId).query(Run.class).single();
    List<Score> scores = jdbc.sql("SELECT id, developer_id, competency_id FROM competency_score WHERE scope_key = ? "
        + "AND methodology_version_id = ? AND as_of = ? ORDER BY id")
        .params(run.scopeKey(), methodologyId, LocalDateTime.ofInstant(asOf.toInstant(), ZoneOffset.UTC))
        .query(Score.class).list();
    scores.forEach(s -> jdbc.sql("INSERT INTO scoped_result (run_id, score_id) VALUES (?, ?)").params(runId, s.id())
        .update());
    if (done.complete()) {
      Optional<Config> config = jdbc.sql("SELECT id, window_months FROM canonical_profile_config "
          + "WHERE status = 'ACTIVE'").query(Config.class).optional();
      if (config.isPresent() && orgWide(run, config.get())) {
        scores.forEach(s -> project(config.get().id(), s, runId, done, run.sourceCutoff(), asOf, now));
      }
      KeyHolder key = new GeneratedKeyHolder();
      jdbc.sql("INSERT INTO assessment_snapshot (run_id, methodology_version_id, scope_fingerprint, source_cutoff, "
          + "coverage_json, finalized_at) VALUES (?, ?, ?, ?, ?, ?)")
          .params(runId, methodologyId, run.scopeKey(), run.sourceCutoff(), done.coverageJson(), now)
          .update(key, "id");
      jdbc.sql("INSERT INTO snapshot_result (snapshot_id, score_id) SELECT ?, score_id FROM scoped_result "
          + "WHERE run_id = ?").params(key.getKey().longValue(), runId).update();
    }
    String publication = done.state().equals("SUCCEEDED") ? "FINALIZED" : "PARTIALLY_PUBLISHED";
    jdbc.sql("UPDATE assessment_run SET publication_state = ? WHERE id = ?").params(publication, runId).update();
    outbox.publishRun(runId, EVENT, event(publication, done, scores.size()), now);
  }

  private static String event(String publication, RunStates.Completion done, int results) {
    return "{\"publicationState\":\"" + publication + "\",\"executionState\":\"" + done.state() + "\",\"results\":"
        + results + "}";
  }

  /** Unrestricted scope (every ACTIVE project and developer, no exclusions) with the config's window. */
  private static boolean orgWide(Run run, Config config) {
    Selectors s = JSON.readValue(run.scopeJson(), Selectors.class);
    return !run.runType().equals("TARGETED_DELTA") && s.groups().isEmpty() && s.projects().isEmpty()
        && s.developers().isEmpty() && s.excludeProjects().isEmpty() && s.excludeDevelopers().isEmpty()
        && s.from() == null && Objects.equals(s.months(), config.windowMonths());
  }

  /** Moves the projection row to {@code s} unless it already holds a newer analysis. */
  private void project(long configId, Score s, long runId, RunStates.Completion done, OffsetDateTime cutoff,
      OffsetDateTime asOf, OffsetDateTime now) {
    String coverage = done.coverageJson();
    if (jdbc.sql("UPDATE canonical_current_profile SET score_id = ?, run_id = ?, coverage_json = ?, "
        + "source_watermark = ?, analysis_watermark = ?, published_watermark = ? WHERE config_id = ? "
        + "AND developer_id = ? AND competency_id = ? AND analysis_watermark <= ?")
        .params(s.id(), runId, coverage, cutoff, asOf, now, configId, s.developerId(), s.competencyId(), asOf)
        .update() == 0) {
      jdbc.sql("INSERT INTO canonical_current_profile (config_id, developer_id, competency_id, score_id, run_id, "
          + "coverage_json, source_watermark, analysis_watermark, published_watermark) SELECT ?, ?, ?, ?, ?, ?, ?, ?, ? "
          + "FROM dual WHERE NOT EXISTS (SELECT 1 FROM canonical_current_profile WHERE config_id = ? "
          + "AND developer_id = ? AND competency_id = ?)")
          .params(configId, s.developerId(), s.competencyId(), s.id(), runId, coverage, cutoff, asOf, now, configId,
              s.developerId(), s.competencyId())
          .update();
    }
  }
}
