package com.smg.scoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** HTTP boundary: RBAC on explanation and lifecycle, four-eyes approval and audit rows. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ScoringApiTest {
  // Cookie + header CSRF like the SPA; csrf() would swap the shared context's token repository for later tests.
  static final Cookie XSRF = new Cookie("XSRF-TOKEN", "t");
  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  final String tag = UUID.randomUUID().toString().substring(0, 8);
  long taxonomy;
  long methodology;

  @BeforeEach
  void seed() {
    for (String u : List.of("t22-author", "t22-approver")) {
      if (jdbc.sql("SELECT COUNT(*) FROM app_user WHERE username = ?").param(u).query(Long.class).single() == 0) {
        jdbc.sql("INSERT INTO app_user (username, display_name, password_hash) VALUES (?, ?, 'x')").params(u, u)
            .update();
      }
    }
    // A RETIRED (immutable) taxonomy holding every indicator MethodologyTest.BASE names: C/A, C/B, D/X.
    jdbc.sql("INSERT INTO taxonomy_version (name, status, approved_by, activated_at) VALUES (?, 'RETIRED', "
        + "(SELECT id FROM app_user WHERE username = 't22-approver'), CURRENT_TIMESTAMP)").param("t22-" + tag).update();
    taxonomy = jdbc.sql("SELECT id FROM taxonomy_version WHERE name = ?").param("t22-" + tag).query(Long.class)
        .single();
    for (String[] n : new String[][] {{"JAVA", "C", "A"}, {"JAVA", "C", "B"}, {"SQL", "D", "X"}}) {
      jdbc.sql("INSERT INTO technology (taxonomy_version_id, code, name) SELECT ?, ?, ? FROM dual WHERE NOT EXISTS "
          + "(SELECT 1 FROM technology WHERE taxonomy_version_id = ? AND code = ?)")
          .params(taxonomy, n[0], n[0], taxonomy, n[0]).update();
      jdbc.sql("INSERT INTO competency (taxonomy_version_id, technology_id, code, name) SELECT ?, t.id, ?, ? "
          + "FROM technology t WHERE t.taxonomy_version_id = ? AND t.code = ? AND NOT EXISTS "
          + "(SELECT 1 FROM competency WHERE taxonomy_version_id = ? AND code = ?)")
          .params(taxonomy, n[1], n[1], taxonomy, n[0], taxonomy, n[1]).update();
      jdbc.sql("INSERT INTO competency_indicator (competency_id, code, name) SELECT id, ?, ? FROM competency "
          + "WHERE taxonomy_version_id = ? AND code = ?").params(n[2], n[2], taxonomy, n[1]).update();
    }
    jdbc.sql("INSERT INTO methodology_version (name, taxonomy_version_id, mapping_rule_version, params_json, status) "
        + "VALUES (?, ?, 'map-1', ?, 'DRAFT')").params("t22-" + tag, taxonomy, MethodologyTest.BASE).update();
    methodology = jdbc.sql("SELECT id FROM methodology_version WHERE name = ?").param("t22-" + tag)
        .query(Long.class).single();
  }

  @AfterEach
  void clean() {
    jdbc.sql("DELETE FROM method_approval WHERE methodology_version_id = ?").param(methodology).update();
    jdbc.sql("DELETE FROM methodology_version WHERE id = ?").param(methodology).update();
    jdbc.sql("DELETE FROM competency_indicator WHERE competency_id IN (SELECT id FROM competency "
        + "WHERE taxonomy_version_id = ?)").param(taxonomy).update();
    jdbc.sql("DELETE FROM competency WHERE taxonomy_version_id = ?").param(taxonomy).update();
    jdbc.sql("DELETE FROM technology WHERE taxonomy_version_id = ?").param(taxonomy).update();
    jdbc.sql("DELETE FROM taxonomy_version WHERE id = ?").param(taxonomy).update();
  }

  ResultActions send(String action, String username, String permission) throws Exception {
    return send(action, username, permission, "{}");
  }

  ResultActions send(String action, String username, String permission, String json) throws Exception {
    return mvc.perform(post("/api/v1/methodologies/" + methodology + action).cookie(XSRF).header("X-XSRF-TOKEN", "t")
        .contentType(MediaType.APPLICATION_JSON).content(json).with(user(username).authorities(() -> permission)));
  }

  long audits(String action, String outcome) {
    return jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = ? AND outcome = ? AND target_id = ?")
        .params(action, outcome, String.valueOf(methodology)).query(Long.class).single();
  }

  @Test
  void explanationNeedsViewAssessments() throws Exception {
    mvc.perform(get("/api/v1/competency-results/1/explanation").with(user("x").authorities(() -> "RUN_ASSESSMENT"))).andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/competency-results/999999999/explanation")
        .with(user("x").authorities(() -> "VIEW_ASSESSMENTS"))).andExpect(status().isNotFound());
  }

  @Test
  void lifecycleOverHttpIsPermissionCheckedFourEyesAndAudited() throws Exception {
    send("/submit", "t22-author", "APPROVE_METHODOLOGY").andExpect(status().isForbidden());
    send("/submit", "t22-author", "MANAGE_METHODOLOGY").andExpect(status().isNoContent());
    String sample = "{\"sampleReviewRef\":\"SR-1\"}";
    send("/approve", "t22-approver", "MANAGE_METHODOLOGY", sample).andExpect(status().isForbidden());
    send("/approve", "t22-author", "APPROVE_METHODOLOGY", sample).andExpect(status().isForbidden());
    for (String noSample : List.of("{}", "{\"sampleReviewRef\":\" \"}", "{\"sampleReviewRef\":\"" + "x".repeat(501) + "\"}")) {
      send("/approve", "t22-approver", "APPROVE_METHODOLOGY", noSample).andExpect(status().isBadRequest());
    }
    send("/approve", "t22-approver", "APPROVE_METHODOLOGY", "{\"sampleReviewRef\":\"" + "x".repeat(500) + "\"}")
        .andExpect(status().isOk()).andExpect(jsonPath("$.rescoreTasks").isNumber());
    send("/approve", "t22-approver", "APPROVE_METHODOLOGY", sample).andExpect(status().isConflict());
    assertThat(jdbc.sql("SELECT status FROM methodology_version WHERE id = ?").param(methodology).query(String.class)
        .single()).isEqualTo("ACTIVE");
    assertThat(audits("METHODOLOGY_SUBMITTED", "SUCCESS")).isOne();
    assertThat(audits("METHODOLOGY_APPROVED", "DENIED")).isOne();
    assertThat(audits("METHODOLOGY_APPROVED", "SUCCESS")).isOne();
    assertThat(audits("METHODOLOGY_ACTIVATED", "SUCCESS")).isOne();
  }

  @Test
  void rejectionNeedsApprovePermissionAndARationale() throws Exception {
    send("/submit", "t22-author", "MANAGE_METHODOLOGY").andExpect(status().isNoContent());
    String why = "{\"rationale\":\"weights not calibrated\"}";
    send("/reject", "t22-approver", "MANAGE_METHODOLOGY", why).andExpect(status().isForbidden());
    send("/reject", "t22-approver", "APPROVE_METHODOLOGY", "{\"rationale\":\" \"}").andExpect(status().isBadRequest());
    send("/reject", "t22-approver", "APPROVE_METHODOLOGY", "{\"rationale\":\"" + "x".repeat(1001) + "\"}")
        .andExpect(status().isBadRequest());
    send("/reject", "t22-approver", "APPROVE_METHODOLOGY", why).andExpect(status().isNoContent());
    assertThat(jdbc.sql("SELECT status FROM methodology_version WHERE id = ?").param(methodology).query(String.class)
        .single()).isEqualTo("DRAFT");
    assertThat(audits("METHODOLOGY_REJECTED", "SUCCESS")).isOne();
  }
}
