package com.smg.publication;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Fresh migrated H2 (MODE=Oracle) with the seeded pilot taxonomy and EXPERIMENTAL pilot methodology, a project and
 * developers ann and bob. Runs, tasks and scores are inserted directly.
 */
final class PublicationDb implements AutoCloseable {
  static final OffsetDateTime NOW = OffsetDateTime.of(2026, 6, 1, 12, 0, 0, 0, ZoneOffset.UTC);
  static final OffsetDateTime CUTOFF = OffsetDateTime.of(2026, 5, 31, 0, 0, 0, 0, ZoneOffset.UTC);

  final HikariDataSource ds = new HikariDataSource();
  final JdbcClient jdbc;
  final TransactionTemplate tx;
  final Publication publication;
  final long project;
  final long ann;
  final long bob;
  final long pilot;
  final long competencyA;
  final long competencyB;
  private long taskSeq;
  private long endpoint;
  private long modelConfig;
  private long sourceSeq;

  PublicationDb() {
    ds.setJdbcUrl("jdbc:h2:mem:pub" + UUID.randomUUID() + ";MODE=Oracle;LOCK_TIMEOUT=10000");
    ds.setUsername("sa");
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    publication = new Publication(ds, Clock.fixed(NOW.toInstant(), ZoneOffset.UTC));
    endpoint = insert("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('GITLAB', 'gl', "
        + "'https://gl.example.internal')");
    project = insert("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
        + "VALUES (?, 1, 'g/a', 'ACTIVE')", endpoint);
    ann = insert("INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) "
        + "VALUES (?, 11, 'ann', 'Ann')", endpoint);
    bob = insert("INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) "
        + "VALUES (?, 12, 'bob', 'Bob')", endpoint);
    pilot = jdbc.sql("SELECT id FROM methodology_version").query(Long.class).single();
    List<Long> competencies = jdbc.sql("SELECT c.id FROM competency c JOIN methodology_version m "
        + "ON m.taxonomy_version_id = c.taxonomy_version_id ORDER BY c.id").query(Long.class).list();
    competencyA = competencies.get(0);
    competencyB = competencies.get(1);
  }

  /** A methodology on the pilot taxonomy whose params only say whether it is experimental. */
  long methodology(String name, boolean experimental) {
    return insert("INSERT INTO methodology_version (name, taxonomy_version_id, mapping_rule_version, params_json, "
        + "status) SELECT ?, taxonomy_version_id, 'm', ?, 'DRAFT' FROM methodology_version WHERE id = ?", name,
        "{\"experimental\":" + experimental + "}", pilot);
  }

  /** A run with this scope JSON and type, frozen on the project, with one task per given state (ACTIVE). */
  long run(String scopeJson, String runType, String scopeKey, String... taskStates) {
    long run = insert("INSERT INTO assessment_run (scope_json, scope_key, run_type, source_cutoff) "
        + "VALUES (?, ?, ?, ?)", scopeJson, scopeKey, runType, CUTOFF);
    jdbc.sql("INSERT INTO run_control (run_id) VALUES (?)").param(run).update();
    jdbc.sql("INSERT INTO run_scope_project (run_id, project_id, inclusion_reason, resolved_at) "
        + "VALUES (?, ?, 'ALL_ACTIVE', ?)").params(run, project, CUTOFF).update();
    for (String state : taskStates) {
      task(run, state, "ACTIVE");
    }
    return run;
  }

  /** {@code typedState} is STATE (type T) or TYPE:STATE. */
  void task(long run, String typedState, String subscription) {
    String[] p = typedState.contains(":") ? typedState.split(":") : new String[] {"T", typedState};
    boolean leased = p[1].equals("RUNNING");
    long id = insert("INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, max_attempts, "
        + "lease_owner, lease_until) VALUES (?, ?, ?, 3, ?, ?)", "f" + ++taskSeq, p[0], p[1], leased ? "w" : null,
        leased ? NOW : null);
    jdbc.sql("INSERT INTO task_subscriber (task_id, run_id, status) VALUES (?, ?, ?)").params(id, run, subscription)
        .update();
  }

  /** A score row; INSUFFICIENT ones have no proficiency and the scorer's reason. */
  long score(long developer, long competency, String scopeKey, long methodology, OffsetDateTime asOf, String state) {
    boolean insufficient = state.equals("INSUFFICIENT");
    return insert("INSERT INTO competency_score (developer_id, competency_id, scope_key, methodology_version_id, "
        + "as_of, proficiency, eci, evidence_state, explanation_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", developer,
        competency, scopeKey, methodology, LocalDateTime.ofInstant(asOf.toInstant(), ZoneOffset.UTC),
        insufficient ? null : new BigDecimal("3.75"), new BigDecimal("40.00"), state,
        insufficient ? "{\"reason\":\"INSUFFICIENT_EVIDENCE\",\"failed\":[\"minSources\"]}" : "{}");
  }

  /** A score whose explanation lists {@code contributions} (as the scorer writes it). */
  long scoreWith(long developer, long competency, String scopeKey, long methodology, OffsetDateTime asOf,
      long... contributions) {
    return insert("INSERT INTO competency_score (developer_id, competency_id, scope_key, methodology_version_id, "
        + "as_of, proficiency, eci, evidence_state, explanation_json) VALUES (?, ?, ?, ?, ?, 5, 50, 'VERIFIED', ?)",
        developer, competency, scopeKey, methodology, LocalDateTime.ofInstant(asOf.toInstant(), ZoneOffset.UTC),
        "{\"contributions\":" + Arrays.toString(contributions).replace(" ", "") + "}");
  }

  /** An observation on a new GitLab merge request whose source event is at {@code eventTime}. */
  long observation(OffsetDateTime eventTime, Long supersedes) {
    long n = ++sourceSeq;
    long object = insert("INSERT INTO source_object (endpoint_id, project_id, object_type, external_id) "
        + "VALUES (?, ?, 'MERGE_REQUEST', ?)", endpoint, project, "mr-" + n);
    long cursor = jdbc.sql("SELECT id FROM source_sync_cursor WHERE project_id = ?").param(project).query(Long.class)
        .optional().orElseGet(() -> insert("INSERT INTO source_sync_cursor (endpoint_id, project_id, cursor_type) "
            + "VALUES (?, ?, 'MERGE_REQUEST')", endpoint, project));
    long batch = insert("INSERT INTO collection_batch (cursor_id, object_count, started_at, finished_at) "
        + "VALUES (?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", cursor);
    return observe(object, batch, eventTime, supersedes);
  }

  /** Once per database (one link per project): an observation on a new Sonar issue of the project's link, whose source event is at {@code eventTime}. */
  long sonarObservation(OffsetDateTime eventTime) {
    long n = ++sourceSeq;
    long user = insert("INSERT INTO app_user (username, display_name, password_hash) VALUES (?, 'S', 'x')", "s" + n);
    long link = insert("INSERT INTO sonar_project_link (endpoint_id, project_id, gitlab_project_ref, "
        + "sonar_project_key, created_by) VALUES (?, ?, ?, ?, ?)", endpoint, project, "g/s" + n, "s" + n, user);
    long cursor = insert("INSERT INTO sonar_cursor (endpoint_id, project_key) VALUES (?, ?)", endpoint, "s" + n);
    long batch = insert("INSERT INTO collection_batch (sonar_cursor_id, object_count, started_at, finished_at) "
        + "VALUES (?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", cursor);
    long object = insert("INSERT INTO source_object (endpoint_id, sonar_project_link_id, object_type, external_id) "
        + "VALUES (?, ?, 'SONAR_ISSUE', ?)", endpoint, link, "issue-" + n);
    return observe(object, batch, eventTime, null);
  }

  private long observe(long object, long batch, OffsetDateTime eventTime, Long supersedes) {
    if (modelConfig == 0) {
      modelConfig = insert("INSERT INTO model_config_version (model_identifier, endpoint_ref, prompt_version, "
          + "schema_version, transport) VALUES ('qwen', 'https://q', 'evidence-1', 'finding-1', 'HTTPS')");
    }
    String fingerprint = String.format("%064d", ++sourceSeq);
    long version = insert("INSERT INTO source_object_version (source_object_id, revision, content_fingerprint, "
        + "event_time, updated_time, batch_id, payload_json, diff_complete) VALUES (?, 1, ?, ?, CURRENT_TIMESTAMP, ?, "
        + "'{}', 1)", object, fingerprint, eventTime, batch);
    return insert("INSERT INTO technical_observation (object_version_id, claim_type, facts_json, extractor_version, "
        + "model_config_id, prompt_version, validator_version, input_fingerprint, supersedes_id) "
        + "VALUES (?, 'C', '{}', 'x1', ?, 'p', 'v1', ?, ?)", version, modelConfig, fingerprint, supersedes);
  }

  /** {@code developer}'s contribution from {@code observation} to the first indicator of {@code competency}. */
  long contribution(long observation, long developer, long competency, long methodology) {
    long indicator = jdbc.sql("SELECT MIN(id) FROM competency_indicator WHERE competency_id = ?").param(competency)
        .query(Long.class).single();
    long map = insert("INSERT INTO observation_competency_map (observation_id, indicator_id, mapping_rule_version) "
        + "VALUES (?, ?, ?)", observation, indicator, "r" + methodology);
    return insert("INSERT INTO competency_contribution (map_id, methodology_version_id, developer_id, competency_id, "
        + "contribution_value) VALUES (?, ?, ?, ?, 1)", map, methodology, developer, competency);
  }

  void publish(long run, long methodology, OffsetDateTime asOf) {
    tx.executeWithoutResult(s -> publication.publish(run, methodology, asOf, scores(run, methodology, asOf)));
  }

  /** The run's scores as the scorer hands them over: its scope's, under {@code methodology} at {@code asOf}. */
  List<Long> scores(long run, long methodology, OffsetDateTime asOf) {
    return jdbc.sql("SELECT s.id FROM competency_score s JOIN assessment_run r ON r.scope_key = s.scope_key "
        + "WHERE r.id = ? AND s.methodology_version_id = ? AND s.as_of = ? ORDER BY s.id")
        .params(run, methodology, LocalDateTime.ofInstant(asOf.toInstant(), ZoneOffset.UTC)).query(Long.class).list();
  }

  long count(String sql, Object... params) {
    return jdbc.sql(sql).params(Arrays.asList(params)).query(Long.class).single();
  }

  long insert(String sql, Object... params) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql(sql).params(Arrays.asList(params)).update(key, "id");
    return key.getKey().longValue();
  }

  @Override
  public void close() {
    ds.close();
  }
}
