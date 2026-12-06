package com.smg.scoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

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
    jdbc.sql(ScoringDb.SEED_LEVELS).param(methodology).update();
  }

  @AfterEach
  void clean() {
    jdbc.sql("DELETE FROM method_approval WHERE methodology_version_id = ?").param(methodology).update();
    jdbc.sql("DELETE FROM methodology_version WHERE id = ? OR name = ?").params(methodology, "t44-" + tag).update();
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

  ResultActions call(MockHttpServletRequestBuilder req, String permission) throws Exception {
    return mvc.perform(req.cookie(XSRF).header("X-XSRF-TOKEN", "t").contentType(MediaType.APPLICATION_JSON)
        .with(user("t22-author").authorities(() -> permission)));
  }

  /** UI-13: list, detail, draft from a version and edit a DRAFT's params, permission-checked and audited. */
  @Test
  void studioListsDraftsAndEditsOverHttp() throws Exception {
    call(get("/api/v1/methodologies"), "RUN_ASSESSMENT").andExpect(status().isForbidden());
    for (String p : List.of("MANAGE_METHODOLOGY", "APPROVE_METHODOLOGY", "VIEW_ASSESSMENTS")) {
      call(get("/api/v1/methodologies"), p).andExpect(status().isOk())
          .andExpect(jsonPath("$[?(@.id == " + methodology + ")].status").value("DRAFT"))
          .andExpect(jsonPath("$[?(@.id == " + methodology + ")].mappingRuleVersion").value("map-1"));
    }
    String detail = "/api/v1/methodologies/" + methodology;
    call(get(detail), "VIEW_ASSESSMENTS").andExpect(status().isForbidden());
    call(get("/api/v1/methodologies/999999999"), "MANAGE_METHODOLOGY").andExpect(status().isNotFound());
    send("/submit", "t22-author", "MANAGE_METHODOLOGY").andExpect(status().isNoContent());
    send("/reject", "t22-approver", "APPROVE_METHODOLOGY", "{\"rationale\":\"recalibrate\"}");
    call(get(detail), "APPROVE_METHODOLOGY").andExpect(status().isOk())
        .andExpect(jsonPath("$.version.name").value("t22-" + tag))
        .andExpect(jsonPath("$.version.taxonomyVersionId").value(taxonomy))
        .andExpect(jsonPath("$.params.decay").value(0.5))
        .andExpect(jsonPath("$.decisions[0].decision").value("REJECTED"))
        .andExpect(jsonPath("$.decisions[0].approver").value("t22-approver"))
        .andExpect(jsonPath("$.decisions[0].rationale").value("recalibrate"))
        .andExpect(jsonPath("$.decisions[0].decidedAt").isString());

    String draft = "{\"sourceId\":" + methodology + ",\"name\":\"t44-" + tag + "\"}";
    call(post("/api/v1/methodologies").content(draft), "APPROVE_METHODOLOGY").andExpect(status().isForbidden());
    for (String bad : List.of("{\"sourceId\":0,\"name\":\"x\"}", "{\"sourceId\":1,\"name\":\" \"}",
        "{\"sourceId\":1,\"name\":\"" + "x".repeat(101) + "\"}")) {
      call(post("/api/v1/methodologies").content(bad), "MANAGE_METHODOLOGY").andExpect(status().isBadRequest());
    }
    String id = call(post("/api/v1/methodologies").content(draft), "MANAGE_METHODOLOGY")
        .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString().replaceAll("\\D", "");
    assertThat(jdbc.sql("SELECT status FROM methodology_version WHERE id = ?").param(Long.parseLong(id))
        .query(String.class).single()).isEqualTo("DRAFT");

    String edit = "/api/v1/methodologies/" + id + "/params";
    String params = MethodologyTest.BASE.replace("\"decay\":0.5", "\"decay\":0.25");
    call(put(edit).content(params), "APPROVE_METHODOLOGY").andExpect(status().isForbidden());
    for (String bad : List.of("[1]", "null", "")) {
      call(put(edit).content(bad), "MANAGE_METHODOLOGY").andExpect(status().isBadRequest());
    }
    call(put(edit).content("{\"decay\":0.25}"), "MANAGE_METHODOLOGY").andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.detail").value("Methodology params are invalid"));
    call(put(edit).content(params), "MANAGE_METHODOLOGY").andExpect(status().isNoContent());
    assertThat(jdbc.sql("SELECT params_json FROM methodology_version WHERE id = ?").param(Long.parseLong(id))
        .query(String.class).single()).contains("\"decay\":0.25");
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action IN ('METHODOLOGY_DRAFTED', "
        + "'METHODOLOGY_EDITED') AND target_id = ?").param(id).query(Long.class).single()).isEqualTo(2);
  }

  /** PR-F057: detail shows the level descriptors; a DRAFT's set is replaced over HTTP, validated and audited. */
  @Test
  void levelDescriptorsAreShownAndReplacedOverHttp() throws Exception {
    String detail = "/api/v1/methodologies/" + methodology;
    call(get(detail), "MANAGE_METHODOLOGY").andExpect(status().isOk())
        .andExpect(jsonPath("$.levels.length()").value(11))
        .andExpect(jsonPath("$.levels[6].label").value("Proficient"))
        .andExpect(jsonPath("$.levels[6].technology").value("*"));
    String levels = detail + "/levels";
    String full = "{\"levels\":[" + IntStream.rangeClosed(0, 10)
        .mapToObj(l -> "{\"technology\":\"*\",\"level\":" + l + ",\"label\":\"L" + l + "\",\"interpretation\":\"i\"},"
            + "{\"technology\":\"JAVA\",\"level\":" + l + ",\"label\":\"J" + l + "\",\"interpretation\":\"i\"}")
        .collect(Collectors.joining(",")) + "]}";
    call(put(levels).content(full), "APPROVE_METHODOLOGY").andExpect(status().isForbidden());
    String one = "{\"technology\":\"*\",\"level\":0,\"label\":\"L\",\"interpretation\":\"i\"}";
    for (String bad : List.of("{}", "{\"levels\":[" + one.replace("0,", "11,") + "]}",
        "{\"levels\":[" + one.replace("\"L\"", "\" \"") + "]}",
        "{\"levels\":[" + one.replace("\"i\"", "\"" + "x".repeat(1001) + "\"") + "]}")) {
      call(put(levels).content(bad), "MANAGE_METHODOLOGY").andExpect(status().isBadRequest());
    }
    call(put(levels).content("{\"levels\":[" + one + "]}"), "MANAGE_METHODOLOGY").andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.detail").value("Level descriptors for * must cover levels 0-10 once each"));
    call(put(levels).content(full), "MANAGE_METHODOLOGY").andExpect(status().isNoContent());
    call(get(detail), "MANAGE_METHODOLOGY").andExpect(jsonPath("$.levels.length()").value(22))
        .andExpect(jsonPath("$.levels[11].label").value("J0"));
    assertThat(audits("METHODOLOGY_LEVELS_EDITED", "SUCCESS")).isOne();
  }

  /** UI-17: viewing needs VIEW_ASSESSMENTS; recording needs methodology authoring or approval; bodies validated. */
  @Test
  void pilotEndpointsArePermissionCheckedAndValidated() throws Exception {
    String results = "/api/v1/pilot/results?methodologyId=" + methodology;
    call(get(results), "MANAGE_METHODOLOGY").andExpect(status().isForbidden());
    call(get(results), "VIEW_ASSESSMENTS").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0))
        .andExpect(jsonPath("$.methodologyId").value(methodology)).andExpect(jsonPath("$.size").value(20));
    for (String bad : List.of("&size=0", "&size=101", "&page=-1")) {
      call(get(results + bad), "VIEW_ASSESSMENTS").andExpect(status().isBadRequest());
    }
    call(get("/api/v1/pilot/distribution"), "MANAGE_METHODOLOGY").andExpect(status().isForbidden());
    call(get("/api/v1/pilot/distribution?methodologyId=" + methodology), "VIEW_ASSESSMENTS")
        .andExpect(status().isOk()).andExpect(jsonPath("$.confident.proficiency.length()").value(10))
        .andExpect(jsonPath("$.lowConfidence.count").value(0));
    String csv = "/api/v1/pilot/calibration.csv?methodologyId=" + methodology;
    call(get(csv), "VIEW_ASSESSMENTS").andExpect(status().isForbidden());
    call(get(csv), "EXPORT_REPORTS").andExpect(status().isForbidden());
    String review = "{\"scoreId\":999999999,\"outcome\":\"AGREE\"}";
    call(post("/api/v1/pilot/reviews").content(review), "VIEW_ASSESSMENTS").andExpect(status().isForbidden());
    for (String bad : List.of("{\"scoreId\":1}", "{\"scoreId\":0,\"outcome\":\"AGREE\"}",
        "{\"scoreId\":1,\"outcome\":\"MAYBE\"}",
        "{\"scoreId\":1,\"outcome\":\"AGREE\",\"deviation\":\"" + "x".repeat(1001) + "\"}",
        "{\"scoreId\":1,\"outcome\":\"DISAGREE\",\"correctionNote\":\"" + "x".repeat(1001) + "\"}")) {
      call(post("/api/v1/pilot/reviews").content(bad), "MANAGE_METHODOLOGY").andExpect(status().isBadRequest());
    }
    for (String p : List.of("MANAGE_METHODOLOGY", "APPROVE_METHODOLOGY")) {
      call(post("/api/v1/pilot/reviews").content(review), p).andExpect(status().isNotFound());
    }
  }
}
