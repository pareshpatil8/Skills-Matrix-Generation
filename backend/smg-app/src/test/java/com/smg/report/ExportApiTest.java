package com.smg.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.smg.audit.AuditService;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.json.JsonMapper;

/** PR-F039: governed exports end to end over the shared test DB (each test seeds its own developers). */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ExportApiTest {
  static final Cookie XSRF = new Cookie("XSRF-TOKEN", "t");
  static final String BASE = "/api/v1/reports/exports";
  static final OffsetDateTime NOW = OffsetDateTime.of(2026, 6, 1, 12, 0, 0, 0, ZoneOffset.UTC);
  static final String ALL_FIELDS = "[\"DEVELOPER\",\"USERNAME\",\"COMPETENCY\",\"EVIDENCE_STATE\",\"PROFICIENCY\","
      + "\"ECI\",\"AS_OF\",\"STATUS\",\"METHODOLOGY\"]";
  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired ExportService exports;
  @Autowired AuditService audit;
  final String me = "t28-" + UUID.randomUUID().toString().substring(0, 8);
  long endpoint;
  long ann;
  long bob;
  List<Long> runs = new java.util.ArrayList<>();
  long team;
  long snapshot;
  String compA;
  String compB;
  String methodology;

  long insert(String sql, Object... params) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql(sql).params(params).update(key, "id");
    return key.getKey().longValue();
  }

  long score(long developer, long competency, long method, String state, String proficiency) {
    return insert("INSERT INTO competency_score (developer_id, competency_id, scope_key, methodology_version_id, "
        + "as_of, proficiency, eci, evidence_state, explanation_json) VALUES (?, ?, 'k', ?, ?, ?, ?, ?, '{}')",
        developer, competency, method, LocalDateTime.of(2026, 6, 1, 12, 0), proficiency == null ? null
            : new java.math.BigDecimal(proficiency), proficiency == null ? null : new java.math.BigDecimal("40.00"),
        state);
  }

  long run(String publication) {
    long id = insert("INSERT INTO assessment_run (scope_json, scope_key, run_type, source_cutoff, publication_state) "
        + "VALUES ('{}', 'k', 'BASELINE', ?, ?)", NOW, publication);
    runs.add(id);
    return id;
  }

  /** Ann (in the team) has two results, Bob one; the snapshot of a FINALIZED run holds all three, the current
   * canonical profile (published by a PARTIALLY_PUBLISHED run) holds Ann's first and Bob's. */
  @BeforeEach
  void seed() {
    endpoint = insert("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('GITLAB', ?, ?)", me, "https://" + me + ".x");
    ann = insert("INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) VALUES (?, 1, 'ann', "
        + "'Ann')", endpoint);
    bob = insert("INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) VALUES (?, 2, 'bob', "
        + "'Bob')", endpoint);
    team = insert("INSERT INTO team (name) VALUES (?)", me);
    jdbc.sql("INSERT INTO team_member (team_id, developer_id, valid_from) VALUES (?, ?, DATE '2020-01-01')")
        .params(team, ann).update();
    long method = jdbc.sql("SELECT MIN(id) FROM methodology_version").query(Long.class).single();
    methodology = jdbc.sql("SELECT name FROM methodology_version WHERE id = ?").param(method).query(String.class)
        .single() + " (version id " + method + ")";
    List<Map<String, Object>> comps = jdbc.sql("SELECT c.id, c.code FROM competency c JOIN methodology_version m "
        + "ON m.taxonomy_version_id = c.taxonomy_version_id WHERE m.id = ? ORDER BY c.code").param(method)
        .query().listOfRows();
    compA = (String) comps.get(0).get("CODE");
    compB = (String) comps.get(1).get("CODE");
    long a = ((Number) comps.get(0).get("ID")).longValue();
    long b = ((Number) comps.get(1).get("ID")).longValue();
    long s1 = score(ann, a, method, "VERIFIED", "3.75");
    long s2 = score(ann, b, method, "INSUFFICIENT", null);
    long s3 = score(bob, a, method, "VERIFIED", "5.00");
    long finalized = run("FINALIZED");
    snapshot = insert("INSERT INTO assessment_snapshot (run_id, methodology_version_id, scope_fingerprint, "
        + "source_cutoff, coverage_json, finalized_at) VALUES (?, ?, 'f', ?, '{}', ?)", finalized, method, NOW, NOW);
    for (long s : List.of(s1, s2, s3)) {
      jdbc.sql("INSERT INTO snapshot_result (snapshot_id, score_id) VALUES (?, ?)").params(snapshot, s).update();
    }
    long partial = run("PARTIALLY_PUBLISHED");
    for (long[] x : new long[][] {{ann, a, s1}, {bob, a, s3}}) {
      jdbc.sql("INSERT INTO canonical_current_profile (config_id, developer_id, competency_id, score_id, run_id, "
          + "coverage_json, source_watermark, analysis_watermark, published_watermark) SELECT id, ?, ?, ?, ?, '{}', "
          + "?, ?, ? FROM canonical_profile_config WHERE status = 'ACTIVE'").params(x[0], x[1], x[2], partial, NOW,
          NOW, NOW).update();
    }
  }

  /** The context's DB is shared: remove everything seeded (audit_event rows stay, as they must). */
  @AfterEach
  void clean() {
    jdbc.sql("DELETE FROM export_audit WHERE requester = ?").param(me).update();
    jdbc.sql("DELETE FROM export_job WHERE requester = ?").param(me).update();
    List<Long> devs = List.of(ann, bob);
    jdbc.sql("DELETE FROM canonical_current_profile WHERE developer_id IN (:d)").param("d", devs).update();
    jdbc.sql("DELETE FROM snapshot_result WHERE snapshot_id = ?").param(snapshot).update();
    jdbc.sql("DELETE FROM assessment_snapshot WHERE id = ?").param(snapshot).update();
    jdbc.sql("DELETE FROM competency_score WHERE developer_id IN (:d)").param("d", devs).update();
    jdbc.sql("DELETE FROM assessment_run WHERE id IN (:r)").param("r", runs).update();
    jdbc.sql("DELETE FROM team_member WHERE team_id = ?").param(team).update();
    jdbc.sql("DELETE FROM team WHERE id = ?").param(team).update();
    jdbc.sql("DELETE FROM developer WHERE id IN (:d)").param("d", devs).update();
    jdbc.sql("DELETE FROM source_endpoint WHERE id = ?").param(endpoint).update();
  }

  RequestPostProcessor as(String... authorities) {
    return user(me).authorities(java.util.Arrays.stream(authorities)
        .map(org.springframework.security.core.authority.SimpleGrantedAuthority::new).toList());
  }

  ResultActions post(String body, RequestPostProcessor who) throws Exception {
    return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(BASE).with(who)
        .cookie(XSRF).header("X-XSRF-TOKEN", "t").contentType(MediaType.APPLICATION_JSON).content(body));
  }

  long request(String body) throws Exception {
    String json = post(body, as("EXPORT_REPORTS", "VIEW_ASSESSMENTS")).andExpect(status().isAccepted())
        .andReturn().getResponse().getContentAsString();
    return JsonMapper.builder().build().readTree(json).get("jobId").asLong();
  }

  byte[] download(long id) throws Exception {
    return mvc.perform(get(BASE + "/" + id + "/file").with(as("EXPORT_REPORTS"))).andExpect(status().isOk())
        .andReturn().getResponse().getContentAsByteArray();
  }

  List<Map<String, Object>> exportAudit(Long job) {
    return jdbc.sql("SELECT permission, outcome, format, assessment, filter_json FROM export_audit WHERE requester = ? "
        + "AND (job_id = ? OR ? IS NULL) ORDER BY id").params(me, job, job).query().listOfRows();
  }

  ExportService.Queued queued(long id) {
    return jdbc.sql("SELECT id, requester, request_json FROM export_job WHERE id = ?").param(id)
        .query(ExportService.Queued.class).single();
  }

  @Test
  void snapshotExportIsQueuedRenderedDownloadedOnceAndAudited() throws Exception {
    long id = request("{\"mask\":false,\"format\":\"XLSX\",\"fields\":" + ALL_FIELDS + ",\"snapshotIds\":[" + snapshot + "]}");
    mvc.perform(get(BASE + "/" + id).with(as("EXPORT_REPORTS"))).andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("QUEUED")).andExpect(jsonPath("$.format").value("XLSX"))
        .andExpect(jsonPath("$.request.snapshotIds[0]").value(snapshot))
        .andExpect(jsonPath("$.request.mask").value(false));
    exports.drain();
    mvc.perform(get(BASE).with(as("EXPORT_REPORTS"))).andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(id)).andExpect(jsonPath("$[0].status").value("READY"))
        .andExpect(jsonPath("$[0].expiresAt").isNotEmpty()).andExpect(jsonPath("$[0].finishedAt").isNotEmpty());
    byte[] file = mvc.perform(get(BASE + "/" + id + "/file").with(as("EXPORT_REPORTS"))).andExpect(status().isOk())
        .andExpect(header().string("Content-Type",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
        .andExpect(header().string("Content-Disposition", "attachment; filename=\"smg-export-" + id + ".xlsx\""))
        .andReturn().getResponse().getContentAsByteArray();
    List<List<String>> cells = ReportFilesTest.cells(file);
    assertThat(cells.subList(0, 3)).containsExactly(List.of("Skill Matrix export #" + id),
        List.of("Methodology: " + methodology), List.of("Status: Published"));
    assertThat(cells.get(3).get(0)).startsWith("Generated (UTC): 20");
    assertThat(cells.subList(4, cells.size())).containsExactly(List.of("Requested by: " + me), List.of("Masking: off"),
        List.of("Raw code and evidence text: excluded"), List.of("Results: 3"),
        List.of("Developer", "Username", "Competency", "Evidence state", "Proficiency (0-10)", "ECI", "As of (UTC)",
            "Status", "Methodology"),
        List.of("Ann", "ann", compA, "VERIFIED", "3.75", "40.00", "2026-06-01T12:00", "Published", methodology),
        List.of("Ann", "ann", compB, "INSUFFICIENT", "No score", "n/a", "2026-06-01T12:00", "Published", methodology),
        List.of("Bob", "bob", compA, "VERIFIED", "5.00", "40.00", "2026-06-01T12:00", "Published", methodology));
    mvc.perform(get(BASE + "/" + id + "/file").with(as("EXPORT_REPORTS"))).andExpect(status().isNotFound());
    assertThat(jdbc.sql("SELECT status, content FROM export_job WHERE id = ?").param(id).query().singleRow())
        .containsEntry("STATUS", "DOWNLOADED").containsEntry("CONTENT", null);
    List<Map<String, Object>> rows = exportAudit(id);
    assertThat(rows).hasSize(1);
    assertThat(rows.get(0)).containsEntry("PERMISSION", "GRANTED").containsEntry("OUTCOME", "SUCCESS")
        .containsEntry("FORMAT", "XLSX")
        .containsEntry("ASSESSMENT", "snapshots [" + snapshot + "]; methodology " + methodology);
    assertThat(audit.query(new AuditService.Filter("EXPORT", null, null, me, null, null), 0, 10).items())
        .extracting(AuditService.Event::action, AuditService.Event::outcome, AuditService.Event::targetId)
        .containsExactly(org.assertj.core.groups.Tuple.tuple("REPORT_DOWNLOADED", "SUCCESS", String.valueOf(id)),
            org.assertj.core.groups.Tuple.tuple("REPORT_EXPORT", "SUCCESS", String.valueOf(id)));
  }

  @Test
  void currentProfileByTeamMaskedAsPdf() throws Exception {
    long id = request("{\"format\":\"PDF\",\"fields\":[\"DEVELOPER\",\"USERNAME\",\"STATUS\"],\"mask\":true,"
        + "\"teamId\":" + team + "}");
    exports.drain();
    byte[] file = mvc.perform(get(BASE + "/" + id + "/file").with(as("EXPORT_REPORTS"))).andExpect(status().isOk())
        .andExpect(header().string("Content-Type", "application/pdf"))
        .andExpect(header().string("Content-Disposition", "attachment; filename=\"smg-export-" + id + ".pdf\""))
        .andReturn().getResponse().getContentAsByteArray();
    String text = ReportFilesTest.text(file).pages().get(0);
    assertThat(text).contains("Status: Provisional: assessment incomplete\n")
        .contains("Masking: names and identities replaced by per-export pseudonyms\n")
        .endsWith("Results: 1\nDeveloper | Username | Status\n"
            + "Developer 1 | Developer 1 | Provisional: assessment incomplete\n");
    assertThat(exportAudit(id).get(0)).containsEntry("ASSESSMENT", "current profile; methodology " + methodology);
  }

  @Test
  void maskingIsStablePerDeveloperAndTheDeveloperFilterNarrows() throws Exception {
    long masked = request("{\"format\":\"XLSX\",\"fields\":[\"DEVELOPER\",\"COMPETENCY\"],\"mask\":true,"
        + "\"snapshotIds\":[" + snapshot + "]}");
    long bobOnly = request("{\"mask\":false,\"format\":\"XLSX\",\"fields\":[\"USERNAME\"],\"developerId\":" + bob + "}");
    exports.drain();
    assertThat(ReportFilesTest.cells(download(masked)).subList(9, 12)).containsExactly(
        List.of("Developer 1", compA), List.of("Developer 1", compB), List.of("Developer 2", compA));
    assertThat(ReportFilesTest.cells(download(bobOnly)).subList(7, 10)).containsExactly(List.of("Results: 1"),
        List.of("Username"), List.of("bob"));
  }

  @Test
  void missingPermissionsAreDeniedAndAudited() throws Exception {
    String body = "{\"mask\":false,\"format\":\"PDF\",\"fields\":[\"DEVELOPER\"],\"teamId\":" + team + "}";
    post(body, as("EXPORT_REPORTS")).andExpect(status().isForbidden());
    post(body, as("VIEW_ASSESSMENTS")).andExpect(status().isForbidden());
    List<Map<String, Object>> rows = exportAudit(null);
    assertThat(rows).hasSize(2).allSatisfy(r -> assertThat(r).containsEntry("PERMISSION", "DENIED")
        .containsEntry("OUTCOME", "DENIED").containsEntry("FORMAT", "PDF").containsEntry("ASSESSMENT", null));
    assertThat((String) rows.get(0).get("FILTER_JSON")).contains("\"teamId\":" + team);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM export_job WHERE requester = ?").param(me).query(Long.class).single())
        .isZero();
    assertThat(audit.query(new AuditService.Filter("EXPORT", "REPORT_EXPORT", "DENIED", me, null, null), 0, 10)
        .total()).isEqualTo(2);
  }

  @Test
  void readsNeedExportReportsAndShowOnlyOwnExports() throws Exception {
    long id = request("{\"mask\":false,\"format\":\"XLSX\",\"fields\":[\"DEVELOPER\"]}");
    for (String url : List.of(BASE, BASE + "/" + id, BASE + "/" + id + "/file")) {
      mvc.perform(get(url).with(as("VIEW_ASSESSMENTS"))).andExpect(status().isForbidden());
    }
    RequestPostProcessor other = user("t28-other").authorities(
        new org.springframework.security.core.authority.SimpleGrantedAuthority("EXPORT_REPORTS"));
    mvc.perform(get(BASE + "/" + id).with(other)).andExpect(status().isNotFound());
    exports.drain();
    mvc.perform(get(BASE + "/" + id + "/file").with(other)).andExpect(status().isNotFound());
    mvc.perform(get(BASE).with(other)).andExpect(status().isOk())
        .andExpect(jsonPath("$[?(@.id == " + id + ")]").isEmpty());
  }

  @Test
  void invalidRequestsAndUnknownScopesAreRefused() throws Exception {
    RequestPostProcessor ok = as("EXPORT_REPORTS", "VIEW_ASSESSMENTS");
    post("{\"mask\":false,\"fields\":[\"DEVELOPER\"]}", ok).andExpect(status().isBadRequest());
    post("{\"mask\":false,\"format\":\"PDF\",\"fields\":[]}", ok).andExpect(status().isBadRequest());
    post("{\"format\":\"PDF\",\"fields\":[\"DEVELOPER\"]}", ok).andExpect(status().isBadRequest());
    post("{\"mask\":false,\"format\":\"PDF\",\"fields\":[\"RAW_CODE\"]}", ok).andExpect(status().isBadRequest());
    post("{\"mask\":false,\"format\":\"PDF\",\"fields\":[\"DEVELOPER\"],\"snapshotIds\":[" + snapshot + ", 0]}", ok)
        .andExpect(status().isBadRequest());
    post("{\"mask\":false,\"format\":\"PDF\",\"fields\":[\"DEVELOPER\"],\"snapshotIds\":[" + snapshot + ", 999999]}", ok)
        .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail").value("Unknown assessment snapshot 999999"));
    post("{\"mask\":false,\"format\":\"PDF\",\"fields\":[\"DEVELOPER\"],\"teamId\":999999}", ok).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.detail").value("Unknown team 999999"));
    post("{\"mask\":false,\"format\":\"PDF\",\"fields\":[\"DEVELOPER\"],\"developerId\":999999}", ok)
        .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail").value("Unknown developer 999999"));
    mvc.perform(get(BASE + "/999999").with(as("EXPORT_REPORTS"))).andExpect(status().isNotFound());
    assertThat(jdbc.sql("SELECT COUNT(*) FROM export_job WHERE requester = ?").param(me).query(Long.class).single())
        .isZero();
  }

  @Test
  void unfetchedFilesExpire() throws Exception {
    long id = request("{\"mask\":false,\"format\":\"XLSX\",\"fields\":[\"DEVELOPER\"],\"developerId\":" + ann + "}");
    exports.drain();
    jdbc.sql("UPDATE export_job SET expires_at = ? WHERE id = ?").params(OffsetDateTime.now().minusSeconds(1), id)
        .update();
    long fresh = request("{\"mask\":false,\"format\":\"XLSX\",\"fields\":[\"DEVELOPER\"],\"developerId\":" + ann + "}");
    exports.drain();
    assertThat(jdbc.sql("SELECT status, content FROM export_job WHERE id = ?").param(id).query().singleRow())
        .containsEntry("STATUS", "EXPIRED").containsEntry("CONTENT", null);
    assertThat(jdbc.sql("SELECT status FROM export_job WHERE id = ?").param(fresh).query(String.class).single())
        .isEqualTo("READY");
    mvc.perform(get(BASE + "/" + id + "/file").with(as("EXPORT_REPORTS"))).andExpect(status().isNotFound());
  }

  @Test
  void tooManyResultsFailOnceAndTheLimitItselfPasses() throws Exception {
    Clock clock = Clock.fixed(NOW.toInstant(), ZoneOffset.UTC);
    ExportService two = new ExportService(jdbc, audit, clock, Duration.ofMinutes(5), 2);
    String body = "{\"mask\":false,\"format\":\"XLSX\",\"fields\":[\"DEVELOPER\"],\"snapshotIds\":[" + snapshot + "],\"developerId\":";
    long tooMany = request("{\"mask\":false,\"format\":\"XLSX\",\"fields\":[\"DEVELOPER\"],\"snapshotIds\":[" + snapshot + "]}");
    long atLimit = request(body + ann + "}");
    two.generate(queued(tooMany));
    two.generate(queued(atLimit));
    two.generate(queued(atLimit)); // already finished: no second store or audit
    assertThat(jdbc.sql("SELECT status, error, finished_at, expires_at FROM export_job WHERE id = ?").param(tooMany)
        .query().singleRow()).containsEntry("STATUS", "FAILED")
        .containsEntry("ERROR", "More than 2 results: narrow the scope").containsEntry("EXPIRES_AT", null);
    assertThat(jdbc.sql("SELECT finished_at, expires_at FROM export_job WHERE id = ?").param(atLimit)
        .query((rs, n) -> List.of(rs.getObject(1, OffsetDateTime.class).toInstant(),
            rs.getObject(2, OffsetDateTime.class).toInstant())).single())
        .containsExactly(NOW.toInstant(), NOW.plusMinutes(5).toInstant());
    assertThat(exportAudit(tooMany)).singleElement().satisfies(r -> assertThat(r).containsEntry("OUTCOME", "FAILURE")
        .containsEntry("ASSESSMENT", "snapshots [" + snapshot + "]; methodology " + methodology));
    assertThat(exportAudit(atLimit)).singleElement().satisfies(r -> assertThat(r).containsEntry("OUTCOME", "SUCCESS"));
    assertThat(ReportFilesTest.cells(download(atLimit)).get(3).get(0))
        .isEqualTo("Generated (UTC): 2026-06-01T12:00Z");
  }

  @Test
  void requestRecordDefaultsSnapshotIds() {
    assertThat(new ExportService.Request(ExportService.Format.PDF, List.of(ExportService.Field.ECI), false, null,
        null, null).snapshotIds()).isEmpty();
  }

}
