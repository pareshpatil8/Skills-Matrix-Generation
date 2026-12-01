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

  PublicationDb() {
    ds.setJdbcUrl("jdbc:h2:mem:pub" + UUID.randomUUID() + ";MODE=Oracle;LOCK_TIMEOUT=10000");
    ds.setUsername("sa");
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    publication = new Publication(ds, Clock.fixed(NOW.toInstant(), ZoneOffset.UTC));
    long endpoint = insert("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('GITLAB', 'gl', "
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

  void publish(long run, long methodology, OffsetDateTime asOf) {
    tx.executeWithoutResult(s -> publication.publish(run, methodology, asOf));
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
