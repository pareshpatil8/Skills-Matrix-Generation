package com.smg.publication;

import com.smg.assessment.RunStates;
import com.smg.assessment.Selectors;
import com.smg.events.Outbox;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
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

  private record Key(long developerId, long competencyId) {
  }

  private record Previous(long developerId, long competencyId, long scoreId, OffsetDateTime sourceWatermark) {
  }

  private record Move(Previous from, long toScoreId) {
  }

  private record Head(long id, long methodologyVersionId, String scopeKey, String explanationJson) {
  }

  /** Bind-list size per IN list (Oracle allows 1000, ORA-01795). */
  static final int CHUNK = 500;
  private static final String OBSERVATIONS = "SELECT c.id, m.observation_id, "
      + "CASE WHEN o.supersedes_id IS NULL THEN 0 ELSE 1 END, "
      + "CASE WHEN EXISTS (SELECT 1 FROM technical_observation n WHERE n.supersedes_id = o.id) THEN 1 ELSE 0 END, "
      + "sv.event_time, CASE WHEN so.sonar_project_link_id IS NULL THEN 0 ELSE 1 END "
      + "FROM competency_contribution c JOIN observation_competency_map m ON m.id = c.map_id "
      + "JOIN technical_observation o ON o.id = m.observation_id "
      + "JOIN source_object_version sv ON sv.id = o.object_version_id "
      + "JOIN source_object so ON so.id = sv.source_object_id WHERE c.id IN (:ids)";

  private final JdbcClient jdbc;
  private final JdbcTemplate batch;
  private final Outbox outbox;
  private final Clock clock;

  Publication(DataSource dataSource, Clock clock) {
    this.jdbc = JdbcClient.create(dataSource);
    this.batch = new JdbcTemplate(dataSource);
    this.outbox = new Outbox(dataSource);
    this.clock = clock;
  }

  /**
   * Publishes {@code scoreIds}, the scores of {@code runId} under {@code methodologyId} at {@code asOf} (UTC, as stored;
   * an unchanged pair keeps its earlier score). Set-based: the statement count grows with chunks, not with scores. Must
   * run in the caller's transaction, after the SCORE task completed in it: the run state is derived from its tasks.
   */
  public void publish(long runId, long methodologyId, OffsetDateTime asOf, List<Long> scoreIds) {
    RunStates.Completion done = RunStates.of(jdbc, runId);
    OffsetDateTime now = OffsetDateTime.now(clock);
    if (done.state().equals("FAILED")) { // none of the run's work succeeded: nothing to publish
      outbox.publishRun(runId, EVENT, event("UNPUBLISHED", done, 0), now);
      return;
    }
    Run run = run(runId);
    List<Score> scores = new ArrayList<>();
    chunks(scoreIds, ids -> scores.addAll(jdbc.sql("SELECT id, developer_id, competency_id FROM competency_score "
        + "WHERE id IN (:ids)").param("ids", ids).query(Score.class).list()));
    scores.sort(Comparator.comparingLong(Score::developerId).thenComparingLong(Score::competencyId)); // lock order
    batch.batchUpdate("INSERT INTO scoped_result (run_id, score_id) VALUES (?, ?)",
        scores.stream().map(s -> new Object[] {runId, s.id()}).toList());
    if (done.complete()) {
      Optional<Config> config = canonical(run);
      Set<Long> oldMethods = config.map(c -> project(c.id(), scores, runId, done.coverageJson(), run.sourceCutoff(),
          asOf, now)).orElse(Set.of());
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

  private static <T> void chunks(List<T> all, Consumer<List<T>> each) {
    for (int i = 0; i < all.size(); i += CHUNK) {
      each.accept(all.subList(i, Math.min(i + CHUNK, all.size())));
    }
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
   * Moves each pair's projection row to its score in {@code scores} (sorted by pair) unless the row already holds that
   * score or a newer analysis, recording each change reason. Returns the replaced methodologies of METHODOLOGY_CHANGEs.
   */
  private Set<Long> project(long configId, List<Score> scores, long runId, String coverage, OffsetDateTime cutoff,
      OffsetDateTime asOf, OffsetDateTime now) {
    Map<Key, Previous> locked = lock(configId, scores);
    List<Score> fresh = scores.stream().filter(s -> !locked.containsKey(key(s))).toList();
    int[] inserted = batch.batchUpdate("INSERT INTO canonical_current_profile (config_id, developer_id, competency_id, "
        + "score_id, run_id, coverage_json, source_watermark, analysis_watermark, published_watermark) "
        + "SELECT ?, ?, ?, ?, ?, ?, ?, ?, ? FROM dual WHERE NOT EXISTS (SELECT 1 FROM canonical_current_profile "
        + "WHERE config_id = ? AND developer_id = ? AND competency_id = ?)", fresh.stream().map(s -> new Object[] {
            configId, s.developerId(), s.competencyId(), s.id(), runId, coverage, cutoff, asOf, now, configId,
            s.developerId(), s.competencyId()}).toList());
    // 0 rows inserted: a concurrent first publication committed after our lock found nothing; its row is lockable
    // now, so take the locked update path (rows we inserted hold their own score and are skipped below)
    locked.putAll(lock(configId, IntStream.range(0, fresh.size()).filter(i -> inserted[i] == 0)
        .mapToObj(fresh::get).toList()));
    List<Score> moving = scores.stream().filter(s -> locked.containsKey(key(s))
        && locked.get(key(s)).scoreId() != s.id()).toList(); // an unchanged pair keeps its row as it is
    int[] updated = batch.batchUpdate("UPDATE canonical_current_profile SET score_id = ?, run_id = ?, "
        + "coverage_json = ?, source_watermark = ?, analysis_watermark = ?, published_watermark = ? WHERE config_id = ? "
        + "AND developer_id = ? AND competency_id = ? AND analysis_watermark <= ?", moving.stream().map(s -> new Object[] {
            s.id(), runId, coverage, cutoff, asOf, now, configId, s.developerId(), s.competencyId(), asOf}).toList());
    List<Move> moved = new ArrayList<>();
    Set<Long> ids = new TreeSet<>();
    for (int i = 0; i < moving.size(); i++) {
      if (updated[i] == 1) {
        Previous p = locked.get(key(moving.get(i)));
        moved.add(new Move(p, moving.get(i).id()));
        ids.add(p.scoreId());
        ids.add(moving.get(i).id());
      }
    }
    Map<Long, ChangeReason.Side> sides = sides(List.copyOf(ids));
    Set<Long> oldMethods = new TreeSet<>();
    List<Object[]> reasons = new ArrayList<>();
    for (Move m : moved) {
      ChangeReason.Side from = sides.get(m.from().scoreId());
      String reason = ChangeReason.of(from, sides.get(m.toScoreId()), m.from().sourceWatermark());
      reasons.add(new Object[] {m.from().scoreId(), m.toScoreId(), reason, now});
      if (reason.equals("METHODOLOGY_CHANGE")) {
        oldMethods.add(from.methodologyId());
      }
    }
    batch.batchUpdate("INSERT INTO score_change_reason (from_score_id, to_score_id, reason, created_at) "
        + "VALUES (?, ?, ?, ?)", reasons);
    return oldMethods;
  }

  private static Key key(Score s) {
    return new Key(s.developerId(), s.competencyId());
  }

  /** Row-locks the projection rows of the developers of {@code scores} (concurrent runs queue here), by pair. */
  private Map<Key, Previous> lock(long configId, List<Score> scores) {
    Map<Key, Previous> rows = new HashMap<>();
    chunks(scores.stream().map(Score::developerId).distinct().toList(), developers -> jdbc.sql("SELECT developer_id, "
        + "competency_id, score_id, source_watermark FROM canonical_current_profile WHERE config_id = :config "
        + "AND developer_id IN (:developers) ORDER BY developer_id, competency_id FOR UPDATE")
        .param("config", configId).param("developers", developers).query(Previous.class).list()
        .forEach(p -> rows.put(new Key(p.developerId(), p.competencyId()), p)));
    return rows;
  }

  /** Each score's methodology, scope key and the observations behind its contributions. */
  private Map<Long, ChangeReason.Side> sides(List<Long> scoreIds) {
    Map<Long, ChangeReason.Side> sides = new HashMap<>();
    Map<Long, List<Long>> owners = new HashMap<>(); // contribution -> scores listing it
    chunks(scoreIds, ids -> jdbc.sql("SELECT id, methodology_version_id, scope_key, explanation_json "
        + "FROM competency_score WHERE id IN (:ids)").param("ids", ids).query(Head.class).list().forEach(h -> {
          sides.put(h.id(), new ChangeReason.Side(h.methodologyVersionId(), h.scopeKey(), new HashMap<>()));
          JSON.readTree(h.explanationJson()).path("contributions").valueStream()
              .forEach(c -> owners.computeIfAbsent(c.asLong(), x -> new ArrayList<>()).add(h.id()));
        }));
    chunks(List.copyOf(owners.keySet()), ids -> jdbc.sql(OBSERVATIONS).param("ids", ids).query(rs -> {
      ChangeReason.Obs o = new ChangeReason.Obs(rs.getInt(3) == 1, rs.getInt(4) == 1,
          rs.getObject(5, OffsetDateTime.class), rs.getInt(6) == 1);
      long observation = rs.getLong(2);
      owners.get(rs.getLong(1)).forEach(score -> sides.get(score).observations().put(observation, o));
    }));
    return sides;
  }
}
