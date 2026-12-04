package com.smg.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Runs on H2 MODE=Oracle by default and on real Oracle under the oracle-it profile (README.md). */
class MigrationTest {

  static final String URL = System.getProperty("smg.db.url", "jdbc:h2:mem:smg;MODE=Oracle;DB_CLOSE_DELAY=-1");
  static final String USER = System.getProperty("smg.db.user", "sa");
  static final boolean H2 = URL.startsWith("jdbc:h2:");
  // Oracle password is read from the environment here, never passed as a system property (it would reach surefire XML).
  static final String PASSWORD = H2 ? "" : System.getenv("SMG_ORACLE_PASSWORD");

  static final String USER_ROW = "INSERT INTO app_user (id, username, display_name, password_hash) "
      + "VALUES (900001, 'it-user', 'IT User', '{bcrypt}x')";

  static final String TASK_ROW = "INSERT INTO analysis_task (id, compatibility_fingerprint, task_type, state, max_attempts) "
      + "VALUES (900001, 'fp-1', 'T', 'READY', 3)";

  static Flyway flyway;
  static MigrateResult first;

  @BeforeAll
  static void migrateFromEmpty() {
    // Oracle: the schema must be a throwaway one; clean wipes it. Guarded by an explicit opt-in.
    boolean cleanOk = H2 || "true".equals(System.getenv("SMG_ORACLE_ALLOW_CLEAN"));
    assertTrue(cleanOk, "set SMG_ORACLE_ALLOW_CLEAN=true to confirm the Oracle schema may be wiped");
    flyway = Flyway.configure().dataSource(URL, USER, PASSWORD).cleanDisabled(H2).load();
    if (!H2) {
      flyway.clean();
    }
    first = flyway.migrate();
  }

  static Connection connect() throws SQLException {
    Connection c = DriverManager.getConnection(URL, USER, PASSWORD);
    c.setAutoCommit(false);
    return c;
  }

  @Test
  void appliesAllMigrationsFromEmpty() {
    assertTrue(first.success);
    assertEquals(flyway.info().applied().length, first.migrationsExecuted);
    assertTrue(first.migrationsExecuted >= 1);
  }

  @Test
  void reRunIsIdempotentAndValidates() {
    assertEquals(0, flyway.migrate().migrationsExecuted);
    assertTrue(flyway.validateWithResult().validationSuccessful);
  }

  @Test
  void createsOnlyPlannedTables() throws Exception {
    List<String> tables = new ArrayList<>();
    try (Connection c = connect();
        ResultSet rs = c.getMetaData().getTables(null, c.getSchema(), "%", new String[] {"TABLE"})) {
      while (rs.next()) {
        tables.add(rs.getString("TABLE_NAME").toUpperCase());
      }
    }
    tables.remove("FLYWAY_SCHEMA_HISTORY");
    assertEquals(expectedTables(), tables.stream().sorted().toList());
  }

  /** D-03: the pilot taxonomy (Java/Spring Boot, Angular, Oracle SQL) is seeded as an EXPERIMENTAL DRAFT, never ACTIVE. */
  @Test
  void pilotTaxonomyIsSeededAsAnExperimentalDraft() throws SQLException {
    try (Connection c = connect(); Statement s = c.createStatement()) {
      try (ResultSet rs = s.executeQuery("SELECT status, experimental, approved_by, activated_at FROM taxonomy_version")) {
        assertTrue(rs.next());
        assertEquals("DRAFT", rs.getString(1));
        assertEquals(1, rs.getInt(2));
        assertEquals(0, rs.getLong(3));
        assertTrue(rs.wasNull());
        assertEquals(null, rs.getObject(4));
        assertTrue(!rs.next());
      }
      try (ResultSet rs = s.executeQuery("SELECT code FROM technology ORDER BY code")) {
        List<String> codes = new ArrayList<>();
        while (rs.next()) {
          codes.add(rs.getString(1));
        }
        assertEquals(List.of("ANGULAR", "JAVA_SPRING_BOOT", "ORACLE_SQL"), codes);
      }
      try (ResultSet rs = s.executeQuery("SELECT COUNT(*), COUNT(DISTINCT competency_id) FROM competency_indicator")) {
        assertTrue(rs.next());
        assertEquals(21, rs.getInt(1));
        assertEquals(3, rs.getInt(2));
      }
    }
  }

  /** T59 PR-F057: every seeded methodology version holds the PRD §17.1 generic anchors, one per level 0..10. */
  @Test
  void pilotMethodologyHasTheGenericLevelDescriptors() throws SQLException {
    try (Connection c = connect(); Statement s = c.createStatement();
        ResultSet rs = s.executeQuery("SELECT COUNT(*), COUNT(DISTINCT score_level), MIN(score_level), "
            + "MAX(score_level), MIN(technology_code), MAX(technology_code), COUNT(DISTINCT methodology_version_id) "
            + "FROM level_descriptor")) {
      assertTrue(rs.next());
      assertEquals(List.of("11", "11", "0", "10", "*", "*", "1"),
          List.of(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
              rs.getString(6), rs.getString(7)));
    }
  }

  @Test
  void validRowsAreAccepted() throws SQLException {
    try (Connection c = connect(); Statement s = c.createStatement()) {
      s.executeUpdate(USER_ROW);
      s.executeUpdate("INSERT INTO app_role (id, code, name) VALUES (900001, 'IT_ROLE', 'IT')");
      s.executeUpdate("INSERT INTO app_user_role (user_id, role_id) VALUES (900001, 900001)");
      s.executeUpdate("INSERT INTO audit_event (category, action, outcome, actor_user_id, reason, "
          + "prior_version_id, new_version_id) VALUES ('CONFIG', 'ROLE_GRANT', 'SUCCESS', 900001, 'why', 'v1', 'v2')");
      s.executeUpdate("INSERT INTO credential_alias (id, alias, secret_ciphertext, key_id, created_by) "
          + "VALUES (900001, 'gitlab-ro', HEXTORAW('0A0B'), 'k1', 900001)");
      s.executeUpdate("INSERT INTO source_endpoint (kind, name, base_url, credential_alias_id) "
          + "VALUES ('GITLAB', 'gl', 'https://gitlab.local', 900001)");
      s.executeUpdate("INSERT INTO execution_domain (id, domain_id, claimed_by) VALUES (1, 'prod-ocp', 'pod-1')");
      s.executeUpdate(TASK_ROW);
      s.executeUpdate("INSERT INTO analysis_task (id, compatibility_fingerprint, task_type, state, pending_deps, max_attempts) "
          + "VALUES (900002, 'fp-2', 'T', 'PENDING', 1, 3)");
      s.executeUpdate("INSERT INTO task_dependency (task_id, depends_on_id) VALUES (900002, 900001)");
      try (ResultSet rs = s.executeQuery("SELECT status, failed_login_count FROM app_user WHERE id = 900001")) {
        assertTrue(rs.next());
        assertEquals("ACTIVE", rs.getString(1));
        assertEquals(0, rs.getInt(2));
      }
      c.rollback();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {
      // unique
      "INSERT INTO app_user (username, display_name, password_hash) VALUES ('it-user', 'Dup', 'x')",
      // username is stored lower case: mixed case, and a case-variant duplicate, are rejected
      "INSERT INTO app_user (username, display_name, password_hash) VALUES ('Mixed', 'M', 'x')",
      "INSERT INTO app_user (username, display_name, password_hash) VALUES ('IT-USER', 'Dup', 'x')",
      // foreign key
      "INSERT INTO app_user_role (user_id, role_id) VALUES (900001, 424242)",
      "INSERT INTO audit_event (category, action, outcome, actor_user_id) VALUES ('SECURITY', 'X', 'SUCCESS', 424242)",
      "INSERT INTO source_endpoint (kind, name, base_url, credential_alias_id) VALUES ('GITLAB', 'g', 'https://g', 424242)",
      // not null, including Oracle's '' = NULL (H2 MODE=Oracle behaves the same)
      "INSERT INTO app_user (username, password_hash) VALUES ('nn', 'x')",
      "INSERT INTO app_user (username, display_name, password_hash) VALUES ('empty', '', 'x')",
      "INSERT INTO audit_event (category, outcome) VALUES ('SECURITY', 'SUCCESS')",
      // check
      "INSERT INTO app_user (username, display_name, password_hash, status) VALUES ('ck', 'Ck', 'x', 'BOGUS')",
      "INSERT INTO app_user (username, display_name, password_hash, failed_login_count) VALUES ('ck2', 'Ck', 'x', -1)",
      "INSERT INTO audit_event (category, action, outcome) VALUES ('OTHER', 'X', 'SUCCESS')",
      "INSERT INTO audit_event (category, action, outcome) VALUES ('SECURITY', 'X', 'MAYBE')",
      "INSERT INTO source_endpoint (kind, name, base_url) VALUES ('JIRA', 'j', 'https://j')",
      "INSERT INTO source_endpoint (kind, name, base_url, enabled) VALUES ('GITLAB', 'e', 'https://e', 2)",
      "INSERT INTO execution_domain (id, domain_id, claimed_by) VALUES (2, 'second', 'pod')",
      "INSERT INTO scheduler_lock (lock_name, holder, locked_at, lease_until) "
          + "VALUES ('s', 'pod', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP - INTERVAL '1' MINUTE)",
      // task engine (V2): fingerprint unique, state set, pending/attempt bounds, lease columns follow state, DAG FKs
      "INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, max_attempts) VALUES ('fp-1', 'T', 'READY', 3)",
      "INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, max_attempts) VALUES ('x', 'T', 'DONE', 3)",
      "INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, max_attempts) VALUES ('x', 'T', 'PENDING', 3)",
      "INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, max_attempts) VALUES ('x', 'T', 'READY', 0)",
      "INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, attempt_count, max_attempts) "
          + "VALUES ('x', 'T', 'READY', 4, 3)",
      "INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, max_attempts) VALUES ('x', 'T', 'LEASED', 3)",
      "INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, max_attempts, lease_owner) "
          + "VALUES ('x', 'T', 'READY', 3, 'w')",
      "INSERT INTO task_dependency (task_id, depends_on_id) VALUES (900001, 900001)",
      "INSERT INTO task_dependency (task_id, depends_on_id) VALUES (900001, 424242)",
      // task sharing (V5): bounded manual retries, run pause flag, subscriber FKs
      "INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, max_attempts, manual_retries) "
          + "VALUES ('x', 'T', 'READY', 3, -1)",
      "INSERT INTO run_control (run_id, paused) VALUES (1, 2)",
      "INSERT INTO task_subscriber (task_id, run_id, status) VALUES (900001, 424242, 'ACTIVE')",
      "INSERT INTO task_subscriber (task_id, run_id, status) VALUES (424242, 1, 'ACTIVE')",
      // AI adapter (V6): exactly two slots, holder and lease together, transport set, attempt FK
      "INSERT INTO api_slot_lease (slot_no) VALUES (3)",
      "UPDATE api_slot_lease SET holder = 'h' WHERE slot_no = 1",
      "INSERT INTO model_config_version (model_identifier, endpoint_ref, prompt_version, schema_version, transport) "
          + "VALUES ('m', 'https://q', 'p', 's', 'FTP')",
      "INSERT INTO task_attempt (task_id, model_config_id, attempt_mode, status, latency_ms, started_at) "
          + "VALUES (900001, 424242, 'PRIMARY', 'SUCCEEDED', 1, CURRENT_TIMESTAMP)",
      // CPU fallback (V13): sample > 0, agreement 0..1, recheck verdict set, recheck columns together, FKs
      "INSERT INTO fallback_qualification (model_identifier, sample_size, agreement, qualified_by) VALUES ('m', 0, 0.5, 'u')",
      "INSERT INTO fallback_qualification (model_identifier, sample_size, agreement, qualified_by) VALUES ('m', 1, 1.5, 'u')",
      "INSERT INTO fallback_recheck (task_id, verdict, fallback_attempt_id) VALUES (900001, 'SKIP', 424242)",
      "INSERT INTO fallback_recheck (task_id, verdict, fallback_attempt_id, recheck_task_id) VALUES (900001, 'SKIP', 1, 900001)",
      // taxonomy (V11): status set, unique name, ACTIVE <=> slot 1, approval recorded, level 0..10, candidate status
      "INSERT INTO taxonomy_version (name, status) VALUES ('x', 'LIVE')",
      "INSERT INTO taxonomy_version (name, status) VALUES ('Pilot taxonomy (EXPERIMENTAL)', 'DRAFT')",
      "INSERT INTO taxonomy_version (name, status, active_slot) VALUES ('x', 'DRAFT', 1)",
      "INSERT INTO taxonomy_version (name, status, active_slot) VALUES ('x', 'ACTIVE', 1)",
      "INSERT INTO taxonomy_version (name, status) VALUES ('x', 'RETIRED')",
      "INSERT INTO technology (taxonomy_version_id, code, name) SELECT id, 'JAVA_SPRING_BOOT', 'dup' FROM taxonomy_version",
      "INSERT INTO role_target (taxonomy_version_id, role_code, competency_id, target_level) "
          + "SELECT taxonomy_version_id, 'R', id, 11 FROM competency",
      "INSERT INTO skill_candidate (technology_code, code, name, status, proposed_by) VALUES ('T', 'C', 'N', 'ACCEPTED', 'u')",
      // scoring (V18): status set, ACTIVE <=> slot 1 with activation time, one ACTIVE, unique name
      "INSERT INTO methodology_version (name, taxonomy_version_id, mapping_rule_version, params_json, status) "
          + "SELECT 'm', id, 'r', '{}', 'LIVE' FROM taxonomy_version",
      "INSERT INTO methodology_version (name, taxonomy_version_id, mapping_rule_version, params_json, status, active_slot) "
          + "SELECT 'm', id, 'r', '{}', 'DRAFT', 1 FROM taxonomy_version",
      "INSERT INTO methodology_version (name, taxonomy_version_id, mapping_rule_version, params_json, status, active_slot) "
          + "SELECT 'm', id, 'r', '{}', 'ACTIVE', 1 FROM taxonomy_version",
      "INSERT INTO methodology_version (name, taxonomy_version_id, mapping_rule_version, params_json, status, active_slot, "
          + "activated_at) SELECT 'm1', id, 'r', '{}', 'ACTIVE', 1, CURRENT_TIMESTAMP FROM taxonomy_version "
          + "UNION ALL SELECT 'm2', id, 'r', '{}', 'ACTIVE', 1, CURRENT_TIMESTAMP FROM taxonomy_version",
      "INSERT INTO methodology_version (name, taxonomy_version_id, mapping_rule_version, params_json, status) "
          + "SELECT 'Pilot methodology (EXPERIMENTAL)', id, 'r', '{}', 'DRAFT' FROM taxonomy_version",
      // T59 (V36): level within 0..10, one descriptor per version, technology and level
      "INSERT INTO level_descriptor (methodology_version_id, technology_code, score_level, label, interpretation) "
          + "SELECT id, 'X', 11, 'l', 'i' FROM methodology_version",
      "INSERT INTO level_descriptor (methodology_version_id, technology_code, score_level, label, interpretation) "
          + "SELECT id, '*', 5, 'l', 'i' FROM methodology_version",
      // T44: three primary slots, a half-set fallback, an unknown authority
      "INSERT INTO ai_config_version (primary_base_url, primary_model, primary_max_output, primary_connect_s, "
          + "primary_request_s, primary_concurrency, created_by) VALUES ('https://q', 'm', 1, 1, 1, 3, 900001)",
      "INSERT INTO ai_config_version (primary_base_url, primary_model, primary_max_output, primary_connect_s, "
          + "primary_request_s, primary_concurrency, fallback_base_url, created_by) "
          + "VALUES ('https://q', 'm', 1, 1, 1, 1, 'http://localhost', 900001)",
      "INSERT INTO ai_config_version (primary_base_url, primary_model, primary_max_output, primary_connect_s, "
          + "primary_request_s, primary_concurrency, fallback_authority, created_by) "
          + "VALUES ('https://q', 'm', 1, 1, 1, 1, 'ANYTHING', 900001)"
  })
  void constraintsRejectInvalidRows(String sql) throws SQLException {
    try (Connection c = connect(); Statement s = c.createStatement()) {
      s.executeUpdate(USER_ROW);
      s.executeUpdate(TASK_ROW);
      SQLException e = assertThrows(SQLException.class, () -> s.executeUpdate(sql));
      assertTrue(e.getSQLState().startsWith("23"), e.getSQLState() + " " + e.getMessage());
      c.rollback();
    }
  }

  @Test
  void sonarTablesEnforceTheirRules() throws SQLException {
    try (Connection c = connect(); Statement s = c.createStatement()) {
      s.executeUpdate(USER_ROW);
      s.executeUpdate("INSERT INTO source_endpoint (id, kind, name, base_url) VALUES (900001, 'SONARQUBE', 'sq', 'https://sq')");
      s.executeUpdate("INSERT INTO source_endpoint (id, kind, name, base_url) VALUES (900002, 'GITLAB', 'gl', 'https://gl')");
      s.executeUpdate("INSERT INTO gitlab_project (id, endpoint_id, gitlab_project_id, path_with_namespace, status) "
          + "VALUES (900001, 900002, 1, 'g/a', 'ACTIVE')");
      s.executeUpdate("INSERT INTO gitlab_project (id, endpoint_id, gitlab_project_id, path_with_namespace, status) "
          + "VALUES (900002, 900002, 2, 'g/b', 'ACTIVE')");
      s.executeUpdate("INSERT INTO sonar_project_link (endpoint_id, gitlab_project_ref, project_id, sonar_project_key, "
          + "created_by) VALUES (900001, 'g/a', 900001, 'k:a', 900001)");
      s.executeUpdate("UPDATE sonar_project_link SET status = 'MISSING' WHERE endpoint_id = 900001");
      s.executeUpdate("INSERT INTO sonar_capability (endpoint_id, capability, status, server_version, edition) "
          + "VALUES (900001, 'ISSUES', 'AVAILABLE', '10.0', 'COMMUNITY')");
      s.executeUpdate("INSERT INTO sonar_coverage (endpoint_id, project_key, evidence, status, object_count) "
          + "VALUES (900001, 'k:a', 'ISSUES', 'PARTIAL', 0)");
      for (String sql : List.of(
          "INSERT INTO sonar_project_link (endpoint_id, gitlab_project_ref, project_id, sonar_project_key, created_by) VALUES (900001, 'g/a2', 900001, 'k:b', 900001)",
          "INSERT INTO sonar_project_link (endpoint_id, gitlab_project_ref, project_id, sonar_project_key, created_by) VALUES (900001, 'g/b', 900002, 'k:a', 900001)",
          "INSERT INTO sonar_project_link (endpoint_id, gitlab_project_ref, project_id, sonar_project_key, created_by) VALUES (424242, 'g/c', 900002, 'k:c', 900001)",
          "INSERT INTO sonar_project_link (endpoint_id, gitlab_project_ref, project_id, sonar_project_key, created_by) VALUES (900001, 'g/c', 424242, 'k:c', 900001)",
          "INSERT INTO sonar_project_link (endpoint_id, gitlab_project_ref, sonar_project_key, created_by) VALUES (900001, 'g/b', 'k:c', 900001)",
          "INSERT INTO sonar_project_link (endpoint_id, gitlab_project_ref, project_id, sonar_project_key, status, created_by) VALUES (900001, 'g/b', 900002, 'k:d', 'ENDED', 900001)",
          "INSERT INTO sonar_capability (endpoint_id, capability, status, server_version, edition) VALUES (900001, 'ISSUES', 'AVAILABLE', '1', 'C')",
          "INSERT INTO sonar_capability (endpoint_id, capability, status, server_version, edition) VALUES (900001, 'X', 'MAYBE', '1', 'C')",
          "INSERT INTO sonar_coverage (endpoint_id, project_key, evidence, status, object_count) VALUES (900001, 'k:a', 'ISSUES', 'AVAILABLE', 0)",
          "INSERT INTO sonar_coverage (endpoint_id, project_key, evidence, status, object_count) VALUES (900001, 'k:b', 'OTHER', 'AVAILABLE', 0)",
          "INSERT INTO sonar_coverage (endpoint_id, project_key, evidence, status, object_count) VALUES (900001, 'k:b', 'ISSUES', 'BOGUS', 0)",
          "INSERT INTO sonar_coverage (endpoint_id, project_key, evidence, status, object_count) VALUES (900001, 'k:b', 'ISSUES', 'AVAILABLE', -1)")) {
        SQLException e = assertThrows(SQLException.class, () -> s.executeUpdate(sql), sql);
        assertTrue(e.getSQLState().startsWith("23"), e.getSQLState() + " " + sql);
      }
      s.executeUpdate("DELETE FROM source_endpoint WHERE id = 900001"); // derived Sonar rows go with the endpoint
      try (ResultSet rs = s.executeQuery("SELECT (SELECT COUNT(*) FROM sonar_project_link) + (SELECT COUNT(*) FROM sonar_capability) "
          + "+ (SELECT COUNT(*) FROM sonar_coverage) FROM dual")) {
        assertTrue(rs.next());
        assertEquals(0, rs.getInt(1));
      }
      c.rollback();
    }
  }

  /** T10 (V12): one profile per GitLab user, at most one VERIFIED owner per alias value, immutable link shape. */
  @Test
  void identityTablesEnforceTheirRules() throws SQLException {
    try (Connection c = connect(); Statement s = c.createStatement()) {
      s.executeUpdate("INSERT INTO source_endpoint (id, kind, name, base_url) VALUES (900001, 'GITLAB', 'gl', 'https://gl')");
      s.executeUpdate("INSERT INTO developer (id, endpoint_id, gitlab_user_id, username, display_name) "
          + "VALUES (900001, 900001, 1, 'a', 'A')");
      s.executeUpdate("INSERT INTO developer (id, endpoint_id, gitlab_user_id, username, display_name) "
          + "VALUES (900002, 900001, 2, 'b', 'B')");
      s.executeUpdate("INSERT INTO developer_alias (developer_id, alias_type, alias_value, verification, verified_key, basis) "
          + "VALUES (900001, 'EMAIL', 'a@x', 'VERIFIED', 'EMAIL:a@x', 'GITLAB_PROFILE')");
      s.executeUpdate("INSERT INTO developer_alias (developer_id, alias_type, alias_value, verification, basis) "
          + "VALUES (NULL, 'EMAIL', 'n@x', 'UNVERIFIED', 'SIGHTING')");
      s.executeUpdate("INSERT INTO team (id, name) VALUES (900001, 't')");
      s.executeUpdate("INSERT INTO team_member (team_id, developer_id, valid_from) VALUES (900001, 900001, DATE '2026-01-01')");
      for (String sql : List.of(
          "INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) VALUES (900001, 1, 'dup', 'D')",
          "INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name, status) VALUES (900001, 3, 'c', 'C', 'MERGED')",
          "UPDATE developer SET status = 'MERGED', merged_into_id = 900001 WHERE id = 900001",
          "INSERT INTO developer_alias (developer_id, alias_type, alias_value, verification, verified_key, basis) "
              + "VALUES (900002, 'EMAIL', 'a@x', 'VERIFIED', 'EMAIL:a@x', 'MANUAL')",
          "INSERT INTO developer_alias (developer_id, alias_type, alias_value, verification, basis) "
              + "VALUES (NULL, 'EMAIL', 'v@x', 'VERIFIED', 'MANUAL')",
          "INSERT INTO developer_alias (developer_id, alias_type, alias_value, verification, verified_key, basis) "
              + "VALUES (900002, 'EMAIL', 'u@x', 'UNVERIFIED', 'EMAIL:u@x', 'MANUAL')",
          "INSERT INTO developer_alias (developer_id, alias_type, alias_value, verification, basis) "
              + "VALUES (900002, 'NAME', 'b', 'UNVERIFIED', 'MANUAL')",
          "INSERT INTO developer_alias (developer_id, alias_type, alias_value, verification, basis) "
              + "VALUES (900002, 'EMAIL', 'b@x', 'MAYBE', 'MANUAL')",
          "INSERT INTO developer_alias (developer_id, alias_type, alias_value, verification, basis) "
              + "VALUES (900001, 'EMAIL', 'a@x', 'UNVERIFIED', 'GUESS')",
          "INSERT INTO team (name) VALUES ('t')",
          "INSERT INTO team_member (team_id, developer_id, valid_from) VALUES (900001, 900001, DATE '2026-01-01')",
          "INSERT INTO team_member (team_id, developer_id, valid_from, valid_to) VALUES (900001, 900002, DATE '2026-01-01', DATE '2026-01-01')",
          "INSERT INTO contribution_link (object_version_id, developer_id, actor_key, role, provenance, confidence) "
              + "VALUES (424242, 900001, 'DEV:900001', 'AUTHOR', 'GITLAB_USER', 1)",
          "INSERT INTO attribution_state (object_version_id, link_count) VALUES (424242, 0)")) {
        SQLException e = assertThrows(SQLException.class, () -> s.executeUpdate(sql), sql);
        assertTrue(e.getSQLState().startsWith("23"), e.getSQLState() + " " + sql);
      }
      c.rollback();
    }
  }

  /** contribution_link CHECKs need a real version row. */
  @ParameterizedTest
  @ValueSource(strings = {
      "VALUES (1, 900001, 'DEV:900002', 'AUTHOR', 'GITLAB_USER', 1)",
      "VALUES (1, NULL, 'DEV:900001', 'AUTHOR', 'GITLAB_USER', 1)",
      "VALUES (1, 900001, 'DEV:900001', 'OWNER', 'GITLAB_USER', 1)",
      "VALUES (1, 900001, 'DEV:900001', 'AUTHOR', 'GUESS', 1)",
      "VALUES (1, 900001, 'DEV:900001', 'AUTHOR', 'GITLAB_USER', 0)",
      "VALUES (1, NULL, 'EMAIL:a@x', 'AUTHOR', 'COMMIT_METADATA', 1.5)"})
  void contributionLinkChecks(String values) throws SQLException {
    try (Connection c = connect(); Statement s = c.createStatement()) {
      s.executeUpdate("INSERT INTO source_endpoint (id, kind, name, base_url) VALUES (900001, 'GITLAB', 'gl', 'https://gl')");
      s.executeUpdate("INSERT INTO gitlab_project (id, endpoint_id, gitlab_project_id, path_with_namespace, status) "
          + "VALUES (900001, 900001, 1, 'g/p', 'ACTIVE')");
      s.executeUpdate("INSERT INTO source_sync_cursor (id, endpoint_id, project_id, cursor_type) VALUES (900001, 900001, 900001, 'COMMIT')");
      s.executeUpdate("INSERT INTO collection_batch (id, cursor_id, object_count, started_at, finished_at) "
          + "VALUES (900001, 900001, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)");
      s.executeUpdate("INSERT INTO source_object (id, endpoint_id, project_id, object_type, external_id) "
          + "VALUES (900001, 900001, 900001, 'COMMIT', 'c')");
      s.executeUpdate("INSERT INTO source_object_version (id, source_object_id, revision, content_fingerprint, event_time, "
          + "updated_time, batch_id, payload_json) VALUES (1, 900001, 1, 'f', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 900001, '{}')");
      s.executeUpdate("INSERT INTO developer (id, endpoint_id, gitlab_user_id, username, display_name) "
          + "VALUES (900001, 900001, 1, 'a', 'A')");
      s.executeUpdate("INSERT INTO contribution_link (object_version_id, developer_id, actor_key, role, provenance, confidence) "
          + "VALUES (1, NULL, 'EMAIL:ok@x', 'AUTHOR', 'COMMIT_METADATA', 0.9)");
      SQLException e = assertThrows(SQLException.class, () -> s.executeUpdate("INSERT INTO contribution_link "
          + "(object_version_id, developer_id, actor_key, role, provenance, confidence) " + values));
      assertTrue(e.getSQLState().startsWith("23") || e.getSQLState().startsWith("22"), e.getSQLState() + " " + values);
      c.rollback();
    }
  }

  /** progress_event_lock (T15) is exactly one row; event types and payloads are mandatory. */
  @Test
  void progressEventOutboxConstraints() throws SQLException {
    try (Connection c = connect(); Statement s = c.createStatement()) {
      assertThrows(SQLException.class, () -> s.executeUpdate("INSERT INTO progress_event_lock (id) VALUES (2)"));
      assertThrows(SQLException.class, () -> s.executeUpdate("INSERT INTO progress_event_lock (id) VALUES (1)"));
      assertThrows(SQLException.class, () -> s.executeUpdate(
          "INSERT INTO progress_event (run_id, event_type, state_json, created_at) VALUES (1, NULL, '{}', CURRENT_TIMESTAMP)"));
      c.rollback();
    }
  }

  /** extraction_result (T16): one row per part and extractor version; SKIP carries reasons, only AI_ELIGIBLE has tokens. */
  @ParameterizedTest
  @ValueSource(strings = {
      "VALUES (1, 'v1', 1, 1, 'AI_ELIGIBLE', NULL, 5, 'f', NULL, '{}')",
      "VALUES (1, 'v1', 1, 1, 'MAYBE', NULL, 0, 'f', NULL, '{}')",
      "VALUES (1, 'v1', 0, 1, 'SKIP', 'X', 0, 'f', NULL, '{}')",
      "VALUES (1, 'v1', 3, 2, 'SKIP', 'X', 0, 'f', NULL, '{}')",
      "VALUES (1, 'v1', 2, 2, 'SKIP', NULL, 0, 'f', NULL, '{}')",
      "VALUES (1, 'v1', 2, 2, 'AI_ELIGIBLE', 'X', 1, 'f', NULL, '{}')",
      "VALUES (1, 'v1', 2, 2, 'DETERMINISTIC_ONLY', NULL, 0, 'f', 900001, '{}')",
      "VALUES (1, 'v1', 2, 2, 'DETERMINISTIC_ONLY', NULL, 1, 'f', NULL, '{}')",
      "VALUES (1, 'v1', 2, 2, 'AI_ELIGIBLE', NULL, -1, 'f', NULL, '{}')",
      "VALUES (1, 'v1', 2, 2, 'SKIP', 'DUPLICATE', 0, 'f', 424242, '{}')",
      "VALUES (424242, 'v1', 1, 1, 'SKIP', 'X', 0, 'f', NULL, '{}')"})
  void extractionResultChecks(String values) throws SQLException {
    try (Connection c = connect(); Statement s = c.createStatement()) {
      s.executeUpdate("INSERT INTO source_endpoint (id, kind, name, base_url) VALUES (900001, 'GITLAB', 'gl', 'https://gl')");
      s.executeUpdate("INSERT INTO gitlab_project (id, endpoint_id, gitlab_project_id, path_with_namespace, status) "
          + "VALUES (900001, 900001, 1, 'g/p', 'ACTIVE')");
      s.executeUpdate("INSERT INTO source_sync_cursor (id, endpoint_id, project_id, cursor_type) VALUES (900001, 900001, 900001, 'COMMIT')");
      s.executeUpdate("INSERT INTO collection_batch (id, cursor_id, object_count, started_at, finished_at) "
          + "VALUES (900001, 900001, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)");
      s.executeUpdate("INSERT INTO source_object (id, endpoint_id, project_id, object_type, external_id) "
          + "VALUES (900001, 900001, 900001, 'MERGE_REQUEST', 'm')");
      s.executeUpdate("INSERT INTO source_object_version (id, source_object_id, revision, content_fingerprint, event_time, "
          + "updated_time, batch_id, payload_json) VALUES (1, 900001, 1, 'f', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 900001, '{}')");
      String insert = "INSERT INTO extraction_result (object_version_id, extractor_version, part_no, part_count, decision, "
          + "skip_reasons, est_prompt_tokens, input_fingerprint, duplicate_of_id, facts_json) ";
      s.executeUpdate(insert + "VALUES (1, 'v1', 1, 2, 'AI_ELIGIBLE', NULL, 5, 'f', NULL, '{}')");
      s.executeUpdate(insert + "VALUES (1, 'v2', 1, 1, 'SKIP', 'DUPLICATE', 0, 'f', "
          + "(SELECT MIN(id) FROM extraction_result), '{}')");
      SQLException e = assertThrows(SQLException.class, () -> s.executeUpdate(insert + values));
      assertTrue(e.getSQLState().startsWith("23"), e.getSQLState() + " " + values);
      c.rollback();
    }
  }

  @Test
  void executionDomainHoldsAtMostOneRow() throws SQLException {
    try (Connection c = connect(); Statement s = c.createStatement()) {
      s.executeUpdate("INSERT INTO execution_domain (id, domain_id, claimed_by) VALUES (1, 'win-desk', 'pc')");
      SQLException e = assertThrows(SQLException.class, () -> s.executeUpdate(
          "INSERT INTO execution_domain (id, domain_id, claimed_by) VALUES (1, 'prod-ocp', 'pod')"));
      assertTrue(e.getSQLState().startsWith("23"), e.getSQLState());
      c.rollback();
    }
  }

  /** Compatibility rule: claim with FOR UPDATE SKIP LOCKED, no FETCH FIRST (ORA-02014 on Oracle). */
  @Test
  void skipLockedSkipsRowsHeldByAnotherTransaction() throws SQLException {
    try (Connection setup = connect(); Statement s = setup.createStatement()) {
      s.executeUpdate("INSERT INTO scheduler_lock VALUES ('it-a', 'p', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)");
      s.executeUpdate("INSERT INTO scheduler_lock VALUES ('it-b', 'p', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)");
      setup.commit();
      try (Connection a = connect(); Connection b = connect();
          Statement sa = a.createStatement(); Statement sb = b.createStatement()) {
        try (ResultSet held = sa.executeQuery("SELECT lock_name FROM scheduler_lock WHERE lock_name = 'it-a' FOR UPDATE")) {
          assertTrue(held.next());
        }
        List<String> claimed = new ArrayList<>();
        try (ResultSet rs = sb.executeQuery(
            "SELECT lock_name FROM scheduler_lock WHERE lock_name LIKE 'it-%' FOR UPDATE SKIP LOCKED")) {
          while (rs.next()) {
            claimed.add(rs.getString(1));
          }
        }
        assertEquals(List.of("it-b"), claimed);
        a.rollback();
        b.rollback();
      } finally {
        s.executeUpdate("DELETE FROM scheduler_lock WHERE lock_name LIKE 'it-%'");
        setup.commit();
      }
    }
  }

  /** Append-only audit as a deployment control: the runtime user is granted SELECT, INSERT only. */
  @Test
  void runtimeUserCannotUpdateOrDeleteAudit() throws SQLException {
    assumeTrue(H2, "Oracle grants are verified by the runbook (needs CREATE USER)");
    try (Connection c = connect(); Statement s = c.createStatement()) {
      s.execute("CREATE USER IF NOT EXISTS smg_app PASSWORD 'it'");
      s.execute("GRANT SELECT, INSERT ON audit_event TO smg_app");
      c.commit();
    }
    try (Connection app = DriverManager.getConnection(URL.replace(";DB_CLOSE_DELAY=-1", ""), "smg_app", "it"); Statement s = app.createStatement()) {
      s.executeUpdate("INSERT INTO audit_event (category, action, outcome) VALUES ('SECURITY', 'IT', 'SUCCESS')");
      for (String sql : List.of("UPDATE audit_event SET outcome = 'FAILURE'", "DELETE FROM audit_event")) {
        SQLException e = assertThrows(SQLException.class, () -> s.executeUpdate(sql));
        assertEquals("90096", e.getSQLState(), e.getMessage()); // H2 "not enough rights"
      }
    }
  }

  /** One table per line, sorted: keeps parallel migration tasks from conflicting on one long line. */
  static List<String> expectedTables() throws java.io.IOException {
    try (var in = MigrationTest.class.getResourceAsStream("/expected-tables.txt")) {
      return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines().filter(l -> !l.isBlank()).toList();
    }
  }
}
