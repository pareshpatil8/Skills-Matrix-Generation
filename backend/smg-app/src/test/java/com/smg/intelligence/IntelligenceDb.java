package com.smg.intelligence;

import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

/**
 * Fresh migrated H2 (MODE=Oracle) with the pilot taxonomy ACTIVE, the pilot methodology, one finalized run and a
 * team. Today is {@link #TODAY}. {@link #statements} counts the statements the controller prepares.
 */
final class IntelligenceDb implements AutoCloseable {
  static final LocalDate TODAY = LocalDate.of(2026, 6, 1);
  static final LocalDateTime AS_OF = LocalDateTime.of(2026, 5, 30, 10, 0);

  final HikariDataSource ds = new HikariDataSource();
  final AtomicInteger statements = new AtomicInteger();
  final JdbcClient jdbc;
  final IntelligenceController api;
  final long taxonomy;
  final long technology;
  final long pilot;
  final long run;
  final long team;
  final long config;
  private final long endpoint;
  private int seq;

  IntelligenceDb() {
    ds.setJdbcUrl("jdbc:h2:mem:intel" + UUID.randomUUID() + ";MODE=Oracle;LOCK_TIMEOUT=10000");
    ds.setUsername("sa");
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    api = api("50");
    long user = insert("INSERT INTO app_user (username, display_name, password_hash) VALUES ('u', 'U', 'x')");
    taxonomy = jdbc.sql("SELECT id FROM taxonomy_version").query(Long.class).single();
    jdbc.sql("UPDATE taxonomy_version SET status = 'ACTIVE', active_slot = 1, approved_by = ?, "
        + "activated_at = CURRENT_TIMESTAMP").param(user).update();
    technology = jdbc.sql("SELECT MIN(id) FROM technology").query(Long.class).single();
    pilot = jdbc.sql("SELECT id FROM methodology_version").query(Long.class).single();
    endpoint = insert("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('GITLAB', 'gl', 'https://gl.x')");
    run = insert("INSERT INTO assessment_run (scope_json, scope_key, run_type, source_cutoff, publication_state) "
        + "VALUES ('{}', 'k', 'BASELINE', CURRENT_TIMESTAMP, 'FINALIZED')");
    team = insert("INSERT INTO team (name) VALUES ('Core')");
    config = jdbc.sql("SELECT id FROM canonical_profile_config WHERE status = 'ACTIVE'").query(Long.class).single();
  }

  /** A controller over this database with {@code lowEciThreshold}, counting its statements. */
  IntelligenceController api(String lowEciThreshold) {
    return new IntelligenceController(JdbcClient.create(counting(ds)),
        Clock.fixed(TODAY.atTime(12, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC),
        new IntelligenceProperties(new BigDecimal(lowEciThreshold)));
  }

  private DataSource counting(DataSource target) {
    return new DelegatingDataSource(target) {
      @Override
      public Connection getConnection() throws java.sql.SQLException {
        Connection c = super.getConnection();
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class},
            (proxy, m, args) -> {
              if (m.getName().startsWith("prepare") || m.getName().equals("createStatement")) {
                statements.incrementAndGet();
              }
              try {
                return m.invoke(c, args);
              } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
              }
            });
      }
    };
  }

  /** A competency of {@code taxonomyVersion} (code sorts before the seeded ones when it starts with A). */
  long competency(long taxonomyVersion, String code) {
    long tech = taxonomyVersion == taxonomy ? technology : insert("INSERT INTO technology (taxonomy_version_id, code, "
        + "name) VALUES (?, ?, 'T')", taxonomyVersion, "T" + ++seq);
    return insert("INSERT INTO competency (taxonomy_version_id, technology_id, code, name) VALUES (?, ?, ?, ?)",
        taxonomyVersion, tech, code, code + " name");
  }

  long draftTaxonomy() {
    return insert("INSERT INTO taxonomy_version (name, status) VALUES (?, 'DRAFT')", "draft" + ++seq);
  }

  long methodology(String name) {
    return insert("INSERT INTO methodology_version (name, taxonomy_version_id, mapping_rule_version, params_json, "
        + "status) VALUES (?, ?, 'm', '{}', 'DRAFT')", name, taxonomy);
  }

  long developer(String username) {
    return insert("INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) VALUES (?, ?, ?, ?)",
        endpoint, ++seq, username, username.toUpperCase());
  }

  void member(long developer, LocalDate from, LocalDate to) {
    jdbc.sql("INSERT INTO team_member (team_id, developer_id, valid_from, valid_to) VALUES (?, ?, ?, ?)")
        .params(team, developer, from, to).update();
  }

  void role(long developer, String role, LocalDate from, LocalDate to) {
    jdbc.sql("INSERT INTO developer_role (developer_id, role_code, valid_from, valid_to) VALUES (?, ?, ?, ?)")
        .params(developer, role, from, to).update();
  }

  void target(String role, long competency, int level) {
    jdbc.sql("INSERT INTO role_target (taxonomy_version_id, role_code, competency_id, target_level) "
        + "VALUES (?, ?, ?, ?)").params(taxonomy, role, competency, level).update();
  }

  /** A canonical (ACTIVE config) result; a null {@code proficiency} is INSUFFICIENT. */
  long result(long developer, long competency, String proficiency, String eci, long methodology) {
    return result(developer, competency, proficiency, eci, methodology, "k", config);
  }

  long result(long developer, long competency, String proficiency, String eci, long methodology, String scope,
      long config) {
    long score = insert("INSERT INTO competency_score (developer_id, competency_id, scope_key, methodology_version_id, "
        + "as_of, proficiency, eci, evidence_state, explanation_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, '{}')", developer,
        competency, scope, methodology, AS_OF, proficiency == null ? null : new BigDecimal(proficiency),
        eci == null ? null : new BigDecimal(eci), proficiency == null ? "INSUFFICIENT" : "VERIFIED");
    jdbc.sql("INSERT INTO canonical_current_profile (config_id, developer_id, competency_id, score_id, run_id, "
        + "coverage_json, source_watermark, analysis_watermark, published_watermark) VALUES (?, ?, ?, ?, ?, '{}', "
        + "CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)").params(config, developer, competency, score, run)
        .update();
    return score;
  }

  /** A finalized snapshot of its own run holding {@code scores}; canonical or not. */
  long snapshot(java.time.OffsetDateTime finalizedAt, boolean canonical, long methodology, long... scores) {
    long own = insert("INSERT INTO assessment_run (scope_json, scope_key, run_type, source_cutoff, publication_state) "
        + "VALUES ('{}', ?, 'BASELINE', CURRENT_TIMESTAMP, 'FINALIZED')", "s" + ++seq);
    long snapshot = insert("INSERT INTO assessment_snapshot (run_id, methodology_version_id, scope_fingerprint, "
        + "source_cutoff, coverage_json, finalized_at, canonical) VALUES (?, ?, 'f', CURRENT_TIMESTAMP, '{}', ?, ?)",
        own, methodology, finalizedAt, canonical ? 1 : 0);
    for (long score : scores) {
      jdbc.sql("INSERT INTO snapshot_result (snapshot_id, score_id) VALUES (?, ?)").params(snapshot, score).update();
    }
    return snapshot;
  }

  long retiredConfig() {
    return insert("INSERT INTO canonical_profile_config (name, window_months, status) VALUES (?, 6, 'RETIRED')",
        "old" + ++seq);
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
