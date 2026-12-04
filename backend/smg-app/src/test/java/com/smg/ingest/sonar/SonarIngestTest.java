package com.smg.ingest.sonar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.smg.ingest.sonar.SonarStub.Issue;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** T08: capability negotiation, collection, delta, 10k partitioning, coverage and the link API, against a JDK HttpServer stub. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class, properties = {"smg.sources.allow-plaintext-http=true", "smg.sonar.result-cap=2000",
    "smg.sonar.issue-overlap=PT10S"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SonarIngestTest {
  static final String TOKEN = "sqa-TOP-SECRET-token";
  static final AtomicInteger SEQ = new AtomicInteger();
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final OffsetDateTime T0 = OffsetDateTime.of(2024, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  final List<SonarStub> stubs = new ArrayList<>();

  @AfterEach
  void stop() {
    stubs.forEach(SonarStub::close);
  }

  // ---- helpers -------------------------------------------------------------------------------------------------
  static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, String... permissions) {
    return b.with(user("admin").authorities(java.util.Arrays.stream(permissions).map(p -> (GrantedAuthority) () -> p).toArray(
        GrantedAuthority[]::new))).cookie(new Cookie("XSRF-TOKEN", "t")).header("X-XSRF-TOKEN", "t")
        .contentType(MediaType.APPLICATION_JSON);
  }

  String send(MockHttpServletRequestBuilder b, String perm, String content, int expected) throws Exception {
    MockHttpServletRequestBuilder req = as(b, perm);
    return mvc.perform(content == null ? req : req.content(content)).andExpect(status().is(expected)).andReturn().getResponse()
        .getContentAsString();
  }

  SonarStub stub(String webservices) throws IOException {
    SonarStub s = new SonarStub(webservices);
    stubs.add(s);
    return s;
  }

  long source(String kind, String url, boolean withCredential) throws Exception {
    String credential = "null";
    if (withCredential) {
      String loc = mvc.perform(as(post("/api/v1/credentials"), "MANAGE_SOURCES")
          .content("{\"alias\":\"sq-" + SEQ.incrementAndGet() + "-" + System.nanoTime() + "\",\"secret\":\"" + TOKEN + "\"}"))
          .andExpect(status().isCreated()).andReturn().getResponse().getHeader("Location");
      credential = loc.substring(loc.lastIndexOf('/') + 1);
    }
    String loc = mvc.perform(as(post("/api/v1/sources"), "MANAGE_SOURCES").content("{\"kind\":\"" + kind + "\",\"name\":\"src-"
        + SEQ.incrementAndGet() + "-" + System.nanoTime() + "\",\"baseUrl\":\"" + url + "\",\"credentialAliasId\":" + credential
        + (withCredential ? ",\"secret\":\"" + TOKEN + "\"" : "") + ",\"enabled\":true}")).andExpect(status().isCreated()).andReturn().getResponse().getHeader("Location");
    return Long.parseLong(loc.substring(loc.lastIndexOf('/') + 1));
  }

  long sonar(SonarStub s) throws Exception {
    return source("SONARQUBE", s.url(), true);
  }

  /** A discovered GitLab project at {@code path}, on a GitLab endpoint of its own; returns the path. */
  String gl(String path) {
    String name = "gl-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
    jdbc.sql("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('GITLAB', ?, ?)")
        .params(name, "https://" + name + ".example.internal").update();
    jdbc.sql("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
        + "VALUES ((SELECT id FROM source_endpoint WHERE name = ?), 1, ?, 'ACTIVE')").params(name, path).update();
    return path;
  }

  String path(long ep, String tail) {
    return "/api/v1/sources/" + ep + "/sonar" + tail;
  }

  JsonNode collect(long ep, String key) throws Exception {
    link(ep, key);
    return JSON.readTree(send(post(path(ep, "/projects/" + key + "/collect")), "MANAGE_SOURCES", null, 200));
  }

  /** Collection needs a link; created once per project key and endpoint. */
  void link(long ep, String key) throws Exception {
    if (jdbc.sql("SELECT COUNT(*) FROM sonar_project_link WHERE endpoint_id = ? AND sonar_project_key = ?").params(ep, key)
        .query(Long.class).single() == 0) {
      send(post(path(ep, "/links")), "MANAGE_SOURCES", link(gl("g/" + SEQ.incrementAndGet() + "/" + ep), key), 201);
    }
  }

  static JsonNode evidence(JsonNode coverage, String name) {
    for (JsonNode n : coverage) {
      if (n.path("evidence").asString().equals(name)) {
        return n;
      }
    }
    throw new AssertionError("no coverage row " + name);
  }

  long versions(long ep, String type) {
    return jdbc.sql("SELECT COUNT(*) FROM source_object_version v JOIN source_object o ON o.id = v.source_object_id "
        + "WHERE o.endpoint_id = ? AND o.object_type = ?").params(ep, type).query(Long.class).single();
  }

  long objects(long ep, String type) {
    return jdbc.sql("SELECT COUNT(*) FROM source_object WHERE endpoint_id = ? AND object_type = ?").params(ep, type)
        .query(Long.class).single();
  }

  String cursor(long ep, String key) {
    return jdbc.sql("SELECT last_successful_value FROM sonar_cursor WHERE endpoint_id = ? AND project_key = ?")
        .params(ep, key).query(String.class).optional().orElse(null);
  }

  long audits(String action, String outcome) {
    return jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = ? AND outcome = ? AND actor_name = 'admin'")
        .params(action, outcome).query(Long.class).single();
  }

  static List<Issue> issues(int n, OffsetDateTime created, String prefix) {
    List<Issue> list = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      list.add(new Issue(prefix + i, created.plusSeconds(i), created.plusSeconds(i)));
    }
    return list;
  }

  // ---- capability negotiation ----------------------------------------------------------------------------------
  @Test
  void communityEditionHasNoPullRequestsAndThatIsNotAnError() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    long ep = sonar(s);
    long negotiated = audits("SONAR_NEGOTIATED", "SUCCESS");
    long collected = audits("SONAR_COLLECTED", "SUCCESS");
    JsonNode snapshot = JSON.readTree(send(post(path(ep, "/negotiate")), "MANAGE_SOURCES", null, 200));
    assertThat(snapshot.path("edition").asString()).isEqualTo("COMMUNITY");
    assertThat(snapshot.path("version").asString()).isEqualTo("6.3.0.1234");

    jdbc.sql("DELETE FROM sonar_capability WHERE endpoint_id = ?").param(ep).update();
    JsonNode coverage = collect(ep, "proj:a");
    assertThat(jdbc.sql("SELECT COUNT(*) FROM sonar_capability WHERE endpoint_id = ?").param(ep).query(Long.class).single())
        .isEqualTo(5); // collect refreshes the snapshot itself
    assertThat(evidence(coverage, "PULL_REQUESTS").path("status").asString()).isEqualTo("UNAVAILABLE");
    assertThat(evidence(coverage, "PULL_REQUESTS").path("note").asString()).contains("api/project_pull_requests", "COMMUNITY");
    assertThat(evidence(coverage, "PULL_REQUESTS").path("objectCount").asInt()).isZero();
    for (String e : List.of("MEASURES", "ISSUES", "BRANCHES", "ANALYSES")) {
      assertThat(evidence(coverage, e).path("status").asString()).isEqualTo("AVAILABLE");
    }
    assertThat(s.count("/api/project_pull_requests/list")).isZero(); // never probed, never invented
    assertThat(objects(ep, "SONAR_PR")).isZero();
    assertThat(audits("SONAR_NEGOTIATED", "SUCCESS")).isEqualTo(negotiated + 1);
    assertThat(audits("SONAR_COLLECTED", "SUCCESS")).isEqualTo(collected + 1);
  }

  @Test
  void developerEditionCollectsEveryEvidenceKind() throws Exception {
    SonarStub s = stub("webservices-list.developer.json");
    long ep = sonar(s);
    send(post(path(ep, "/negotiate")), "MANAGE_SOURCES", null, 200);
    JsonNode caps = JSON.readTree(send(get(path(ep, "/capabilities")), "VIEW_ASSESSMENTS", null, 200));
    assertThat(caps).hasSize(5);
    assertThat(caps.toString()).doesNotContain("UNAVAILABLE");

    JsonNode coverage = collect(ep, "proj:a");
    assertThat(coverage).hasSize(5);
    assertThat(coverage.toString()).doesNotContain("UNAVAILABLE", "FAILED", "PARTIAL");
    assertThat(evidence(coverage, "ISSUES").path("objectCount").asInt()).isEqualTo(1);
    assertThat(evidence(coverage, "BRANCHES").path("objectCount").asInt()).isEqualTo(2);
    assertThat(objects(ep, "SONAR_MEASURES")).isEqualTo(1);
    assertThat(objects(ep, "SONAR_ISSUE")).isEqualTo(1);
    assertThat(objects(ep, "SONAR_BRANCH")).isEqualTo(2);
    assertThat(objects(ep, "SONAR_PR")).isEqualTo(1);
    // T41: analyses keep their revision when the server exposes one, dated by the analysis
    assertThat(objects(ep, "SONAR_ANALYSIS")).isEqualTo(2);
    assertThat(jdbc.sql("SELECT v.payload_json FROM source_object_version v JOIN source_object o "
        + "ON o.id = v.source_object_id WHERE o.endpoint_id = ? AND o.object_type = 'SONAR_ANALYSIS' "
        + "AND v.event_time = ?").params(ep, java.time.OffsetDateTime.parse("2013-05-13T17:55:39+02:00"))
        .query(String.class).single()).contains("\"revision\":\"2a3f1b7c9d0e4f5a6b7c8d9e0f1a2b3c4d5e6f70\"");
    assertThat(s.requests).contains("/api/project_analyses/search");
    assertThat(jdbc.sql("SELECT b.object_count FROM collection_batch b JOIN sonar_cursor c ON c.id = b.sonar_cursor_id "
        + "WHERE c.endpoint_id = ?").param(ep).query(Long.class).single()).isEqualTo(7);
    assertThat(cursor(ep, "proj:a")).isEqualTo("2013-05-13T17:55:39+02:00");
    assertThat(s.auth.get("/api/measures/component")).startsWith("Basic ");
    JsonNode again = JSON.readTree(send(get(path(ep, "/projects/proj:a/coverage")), "VIEW_ASSESSMENTS", null, 200));
    assertThat(again).hasSize(5);
    assertThat(again.toString()).doesNotContain(TOKEN);
  }

  @Test
  void renegotiationReplacesTheSnapshotWhenTheServerChanges() throws Exception {
    SonarStub s = stub("webservices-list.developer.json");
    long ep = sonar(s);
    send(post(path(ep, "/negotiate")), "MANAGE_SOURCES", null, 200);
    s.body.put("/api/webservices/list", SonarStub.fixture("webservices-list.community.json"));
    send(post(path(ep, "/negotiate")), "MANAGE_SOURCES", null, 200);
    JsonNode caps = JSON.readTree(send(get(path(ep, "/capabilities")), "MANAGE_SOURCES", null, 200));
    assertThat(caps).hasSize(5);
    assertThat(caps.toString()).contains("UNAVAILABLE");
  }

  // ---- idempotence and supersession ----------------------------------------------------------------------------
  @Test
  void unchangedRerunAddsNoVersionAndChangedContentAddsOne() throws Exception {
    SonarStub s = stub("webservices-list.developer.json");
    long ep = sonar(s);
    collect(ep, "proj:a");
    collect(ep, "proj:a");
    for (String t : List.of("SONAR_MEASURES", "SONAR_ISSUE", "SONAR_BRANCH", "SONAR_PR")) {
      assertThat(versions(ep, t)).as(t).isEqualTo(objects(ep, t));
    }
    s.body.put("/api/measures/component", SonarStub.fixture("measures-component.json").replace("81.3", "90.0"));
    s.body.put("/api/issues/search", SonarStub.fixture("issues-search.json").replace("\"updateDate\": \"2013-05-13T17:55:39+0200\"",
        "\"updateDate\": \"2014-05-13T17:55:39+0200\""));
    collect(ep, "proj:a");
    assertThat(versions(ep, "SONAR_MEASURES")).isEqualTo(2);
    assertThat(versions(ep, "SONAR_ISSUE")).isEqualTo(2);
    assertThat(versions(ep, "SONAR_BRANCH")).isEqualTo(2);
    assertThat(jdbc.sql("SELECT MAX(revision) FROM source_object_version v JOIN source_object o ON o.id = v.source_object_id "
        + "WHERE o.endpoint_id = ? AND o.object_type = 'SONAR_MEASURES'").param(ep).query(Integer.class).single()).isEqualTo(2);
  }

  @Test
  void issueAuthorIsLabelledScmBlameWithLowConfidence() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    long ep = sonar(s);
    collect(ep, "proj:a");
    String payload = jdbc.sql("SELECT payload_json FROM source_object_version v JOIN source_object o ON o.id = v.source_object_id "
        + "WHERE o.endpoint_id = ? AND o.object_type = 'SONAR_ISSUE'").param(ep).query(String.class).single();
    JsonNode n = JSON.readTree(payload);
    assertThat(n.path("authorSource").asString()).isEqualTo("SCM_BLAME");
    assertThat(n.path("attributionConfidence").asString()).isEqualTo("LOW");
    assertThat(n.path("issue").path("author").isString()).isTrue();
  }

  // ---- paging, delta, 10,000 cap -------------------------------------------------------------------------------
  @Test
  void followsPagesOfFiveHundred() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    s.dataset = issues(1200, T0, "p-");
    long ep = sonar(s);
    JsonNode coverage = collect(ep, "proj:a");
    assertThat(objects(ep, "SONAR_ISSUE")).isEqualTo(1200);
    assertThat(s.count("/api/issues/search")).isEqualTo(3);
    assertThat(evidence(coverage, "ISSUES").path("note").isNull()).isTrue();
  }

  @Test
  void deltaStopsOnTheFirstPageEvenWhenMorePagesExist() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    List<Issue> all = issues(1200, T0, "d-");
    s.dataset = all;
    long ep = sonar(s);
    collect(ep, "proj:a");
    long before = s.count("/api/issues/search");
    List<Issue> next = new ArrayList<>(all.subList(0, 1190));
    for (Issue i : all.subList(1190, 1200)) {
      next.add(new Issue(i.key(), i.created(), i.updated().plusDays(1))); // ten fresh updates, 1190 older ones
    }
    s.dataset = next;
    collect(ep, "proj:a");
    assertThat(s.count("/api/issues/search") - before).isEqualTo(1);
    assertThat(versions(ep, "SONAR_ISSUE")).isEqualTo(1210);
  }

  @Test
  void aWindowOfExactlyTheCapIsNeitherSplitNorTruncated() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    s.dataset = issues(2000, T0, "c-");
    long ep = sonar(s);
    JsonNode issues = evidence(collect(ep, "proj:a"), "ISSUES");
    assertThat(issues.path("status").asString()).isEqualTo("AVAILABLE");
    assertThat(issues.path("note").isNull()).isTrue();
    assertThat(objects(ep, "SONAR_ISSUE")).isEqualTo(2000);
    assertThat(s.count("/api/issues/search")).isEqualTo(4);
  }

  @Test
  void partitionsByCreationDateBeyondTheCapAndSaysSo() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    List<Issue> all = issues(1100, OffsetDateTime.of(2010, 6, 1, 0, 0, 0, 0, ZoneOffset.UTC), "a-");
    all.addAll(issues(1100, OffsetDateTime.of(2020, 6, 1, 0, 0, 0, 0, ZoneOffset.UTC), "b-"));
    s.dataset = all;
    long ep = sonar(s);
    JsonNode issues = evidence(collect(ep, "proj:a"), "ISSUES");
    assertThat(objects(ep, "SONAR_ISSUE")).isEqualTo(2200);
    assertThat(issues.path("status").asString()).isEqualTo("AVAILABLE");
    assertThat(issues.path("note").asString()).contains("cap of 2000", "2 creation-date windows").doesNotContain("truncated");
    assertThat(issues.path("objectCount").asInt()).isEqualTo(2200);
    assertThat(cursor(ep, "proj:a")).isNotNull();
  }

  @Test
  void aSingleSecondBeyondTheCapIsPartialAndDoesNotAdvanceTheCursor() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    List<Issue> same = new ArrayList<>();
    for (int i = 0; i < 2001; i++) {
      same.add(new Issue("x-" + i, T0, T0.plusSeconds(i)));
    }
    s.dataset = same;
    long ep = sonar(s);
    JsonNode issues = evidence(collect(ep, "proj:a"), "ISSUES");
    assertThat(issues.path("status").asString()).isEqualTo("PARTIAL");
    assertThat(issues.path("note").asString()).contains("cap", "truncated", "cursor not advanced");
    assertThat(issues.path("objectCount").asInt()).isEqualTo(2000);
    assertThat(cursor(ep, "proj:a")).isNull();
  }

  @Test
  void deltaRunStopsAtTheWatermarkAndStoresOnlyWhatChanged() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    s.dataset = List.of(new Issue("i1", T0, T0.plusSeconds(1)), new Issue("i2", T0, T0.plusSeconds(2)),
        new Issue("i3", T0, T0.plusSeconds(3)));
    long ep = sonar(s);
    collect(ep, "proj:a");
    assertThat(cursor(ep, "proj:a")).isEqualTo(T0.plusSeconds(3).toString().replace("Z", "Z"));
    s.dataset = List.of(new Issue("i1", T0, T0.plusSeconds(4)), new Issue("i2", T0, T0.plusSeconds(2)),
        new Issue("i3", T0, T0.plusSeconds(3)), new Issue("i4", T0.minusSeconds(9), T0.minusSeconds(7)),
        new Issue("i5", T0.minusSeconds(9), T0.minusSeconds(8)));
    JsonNode issues = evidence(collect(ep, "proj:a"), "ISSUES");
    // i1 changed; i2 and i3 are re-read unchanged; i4 (late, inside the 10 s overlap) is caught; i5 is older
    assertThat(issues.path("objectCount").asInt()).isEqualTo(4);
    assertThat(versions(ep, "SONAR_ISSUE")).isEqualTo(5);
    assertThat(cursor(ep, "proj:a")).isEqualTo(T0.plusSeconds(4).toString());
    s.dataset = List.of();
    assertThat(evidence(collect(ep, "proj:a"), "ISSUES").path("objectCount").asInt()).isZero();
    SonarStub empty = stub("webservices-list.community.json");
    empty.dataset = List.of();
    long fresh = sonar(empty);
    collect(fresh, "proj:a");
    assertThat(cursor(fresh, "proj:a")).isNull(); // nothing seen yet: no mark
    assertThat(cursor(ep, "proj:a")).isEqualTo(T0.plusSeconds(4).toString()); // an empty run never moves it back
  }

  // ---- per-evidence outcomes -----------------------------------------------------------------------------------
  @Test
  void forbiddenAbsentAndBrokenEvidenceBecomeCoverageNotErrors() throws Exception {
    SonarStub s = stub("webservices-list.developer.json");
    s.status.put("/api/measures/component", 403);
    s.status.put("/api/project_branches/list", 404);
    s.status.put("/api/issues/search", 500);
    s.status.put("/api/project_pull_requests/list", 302);
    long ep = sonar(s);
    JsonNode coverage = collect(ep, "proj:a");
    assertThat(evidence(coverage, "MEASURES").path("status").asString()).isEqualTo("UNAVAILABLE");
    assertThat(evidence(coverage, "MEASURES").path("note").asString()).isEqualTo("AUTH");
    assertThat(evidence(coverage, "BRANCHES").path("status").asString()).isEqualTo("FAILED"); // the linked project is gone
    assertThat(evidence(coverage, "BRANCHES").path("note").asString()).isEqualTo(SonarStore.SOURCE_GONE + "NOT_FOUND");
    assertThat(linkStatus(ep)).isEqualTo("MISSING");
    assertThat(evidence(coverage, "ISSUES").path("status").asString()).isEqualTo("FAILED");
    assertThat(evidence(coverage, "ISSUES").path("note").asString()).isEqualTo("HTTP_ERROR");
    assertThat(evidence(coverage, "PULL_REQUESTS").path("status").asString()).isEqualTo("FAILED");
    assertThat(cursor(ep, "proj:a")).isNull();
    assertThat(coverage.toString()).doesNotContain(TOKEN);
  }

  String linkStatus(long ep) {
    return jdbc.sql("SELECT status FROM sonar_project_link WHERE endpoint_id = ?").param(ep).query(String.class).single();
  }

  @Test
  void aProjectThatWorkedAndIsNowDeniedIsRevokedNotACapabilityGap() throws Exception {
    SonarStub s = stub("webservices-list.developer.json");
    long ep = sonar(s);
    collect(ep, "proj:a");
    assertThat(linkStatus(ep)).isEqualTo("ACTIVE");
    s.status.put("/api/measures/component", 403);
    s.status.put("/api/issues/search", 401);
    s.status.put("/api/project_branches/list", 500);
    JsonNode coverage = collect(ep, "proj:a");
    assertThat(evidence(coverage, "MEASURES").path("status").asString()).isEqualTo("FAILED");
    assertThat(evidence(coverage, "MEASURES").path("note").asString()).isEqualTo(SonarStore.SOURCE_GONE + "AUTH");
    assertThat(evidence(coverage, "ISSUES").path("note").asString()).isEqualTo(SonarStore.SOURCE_GONE + "AUTH");
    assertThat(evidence(coverage, "BRANCHES").path("note").asString()).isEqualTo("HTTP_ERROR"); // a failure, not a loss
    assertThat(linkStatus(ep)).isEqualTo("MISSING");
    s.status.clear();
    collect(ep, "proj:a");
    assertThat(linkStatus(ep)).isEqualTo("ACTIVE"); // access restored
    s.status.put("/api/server/version", 500);
    send(post(path(ep, "/projects/proj:a/collect")), "MANAGE_SOURCES", null, 502);
    assertThat(linkStatus(ep)).isEqualTo("ACTIVE");
    s.status.put("/api/server/version", 401); // the token itself was revoked
    send(post(path(ep, "/projects/proj:a/collect")), "MANAGE_SOURCES", null, 502);
    assertThat(linkStatus(ep)).isEqualTo("MISSING");
  }

  @Test
  void aFullyRevokedProjectStaysMissingOnTheNextCollection() throws Exception {
    SonarStub s = stub("webservices-list.developer.json");
    long ep = sonar(s);
    collect(ep, "proj:a");
    for (String path : List.of("/api/measures/component", "/api/issues/search", "/api/project_branches/list",
        "/api/project_pull_requests/list", "/api/project_analyses/search")) {
      s.status.put(path, 403);
    }
    collect(ep, "proj:a");
    assertThat(linkStatus(ep)).isEqualTo("MISSING");
    JsonNode second = collect(ep, "proj:a"); // every coverage row is FAILED now: the link itself remembers the loss
    assertThat(linkStatus(ep)).isEqualTo("MISSING");
    assertThat(evidence(second, "MEASURES").path("note").asString()).isEqualTo(SonarStore.SOURCE_GONE + "AUTH");
  }

  @Test
  void aTokenThatNeverWorkedLeavesTheLinkActive() throws Exception {
    SonarStub s = stub("webservices-list.developer.json");
    s.status.put("/api/server/version", 403);
    long ep = sonar(s);
    link(ep, "proj:a");
    send(post(path(ep, "/projects/proj:a/collect")), "MANAGE_SOURCES", null, 502);
    s.status.put("/api/server/version", 500);
    send(post(path(ep, "/projects/proj:a/collect")), "MANAGE_SOURCES", null, 502);
    assertThat(linkStatus(ep)).isEqualTo("ACTIVE");
  }

  static Stream<Arguments> malformed() {
    return Stream.of(
        Arguments.of("/api/measures/component", "MEASURES", "{\"component\":{}}"),
        Arguments.of("/api/measures/component", "MEASURES", "not json"),
        Arguments.of("/api/issues/search", "ISSUES", "{\"paging\":{},\"issues\":[]}"),
        Arguments.of("/api/issues/search", "ISSUES", "{\"paging\":{\"total\":1}}"),
        Arguments.of("/api/issues/search", "ISSUES", "{\"paging\":{\"total\":1},\"issues\":[{\"key\":\"k\"}]}"),
        Arguments.of("/api/issues/search", "ISSUES",
            "{\"paging\":{\"total\":1},\"issues\":[{\"key\":\"k\",\"updateDate\":\"yesterday\"}]}"),
        Arguments.of("/api/issues/search", "ISSUES",
            "{\"paging\":{\"total\":1},\"issues\":[{\"updateDate\":\"2020-01-01T00:00:00+0000\"}]}"),
        Arguments.of("/api/issues/search", "ISSUES",
            "{\"paging\":{\"total\":1},\"issues\":[{\"key\":\"\",\"updateDate\":\"2020-01-01T00:00:00+0000\"}]}"),
        Arguments.of("/api/project_branches/list", "BRANCHES", "{}"),
        Arguments.of("/api/project_branches/list", "BRANCHES", "{\"branches\":[{\"name\":\"m\",\"analysisDate\":\"x\"}]}"),
        Arguments.of("/api/project_branches/list", "BRANCHES", "{\"branches\":[{}]}"),
        Arguments.of("/api/project_pull_requests/list", "PULL_REQUESTS", "{}"),
        Arguments.of("/api/project_analyses/search", "ANALYSES", "{}"),
        Arguments.of("/api/project_analyses/search", "ANALYSES", "{\"analyses\":[{\"key\":\"a\",\"date\":\"x\"}]}"));
  }

  @ParameterizedTest
  @MethodSource("malformed")
  void malformedPayloadsFailTheEvidenceAndStoreNothingOfIt(String endpoint, String evidence, String body) throws Exception {
    SonarStub s = stub("webservices-list.developer.json");
    s.body.put(endpoint, body);
    long ep = sonar(s);
    JsonNode coverage = collect(ep, "proj:a");
    assertThat(evidence(coverage, evidence).path("status").asString()).isEqualTo("FAILED");
    assertThat(evidence(coverage, evidence).path("note").asString()).isEqualTo("BAD_RESPONSE");
    assertThat(coverage.toString()).containsOnlyOnce("FAILED");
    assertThat(cursor(ep, "proj:a")).isEqualTo(evidence.equals("ISSUES") ? null : "2013-05-13T17:55:39+02:00");
  }

  @Test
  void branchWithoutAnalysisDateFallsBackToCollectionTime() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    s.body.put("/api/project_branches/list", "{\"branches\":[{\"name\":\"never-analysed\"}]}");
    long ep = sonar(s);
    collect(ep, "proj:a");
    assertThat(jdbc.sql("SELECT COUNT(*) FROM source_object_version v JOIN source_object o ON o.id = v.source_object_id "
        + "WHERE o.endpoint_id = ? AND o.object_type = 'SONAR_BRANCH' AND v.event_time IS NOT NULL").param(ep).query(Long.class)
        .single()).isEqualTo(1);
  }

  @Test
  void projectKeyIsUrlEncodedInQueries() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    long ep = sonar(s);
    collect(ep, "group:app_1.x-y");
    assertThat(s.count("/api/measures/component")).isEqualTo(1);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM source_object WHERE endpoint_id = ? AND external_id = 'measures:group:app_1.x-y'")
        .param(ep).query(Long.class).single()).isEqualTo(1);
  }

  // ---- negotiation failures ------------------------------------------------------------------------------------
  static Stream<Arguments> badNegotiation() {
    return Stream.of(
        Arguments.of("/api/webservices/list", 500, null),
        Arguments.of("/api/server/version", 403, null),
        Arguments.of("/api/webservices/list", 200, "{\"webServices\":\"nope\"}"),
        Arguments.of("/api/webservices/list", 200, "not json"),
        Arguments.of("/api/server/version", 200, "  \n"),
        Arguments.of("/api/server/version", 200, "9".repeat(65)));
  }

  @Test
  void aVersionOfExactlySixtyFourCharactersIsAccepted() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    s.body.put("/api/server/version", "9".repeat(64));
    long ep = sonar(s);
    send(post(path(ep, "/negotiate")), "MANAGE_SOURCES", null, 200);
  }

  @ParameterizedTest
  @MethodSource("badNegotiation")
  void failedNegotiationIsABadGatewayAndAudited(String endpoint, int code, String body) throws Exception {
    SonarStub s = stub("webservices-list.developer.json");
    if (body == null) {
      s.status.put(endpoint, code);
    } else {
      s.body.put(endpoint, body);
    }
    long ep = sonar(s);
    link(ep, "proj:a");
    long before = audits("SONAR_COLLECTED", "FAILURE");
    String problem = send(post(path(ep, "/projects/proj:a/collect")), "MANAGE_SOURCES", null, 502);
    assertThat(problem).contains("SonarQube request failed").doesNotContain(TOKEN);
    assertThat(audits("SONAR_COLLECTED", "FAILURE")).isEqualTo(before + 1);
    send(post(path(ep, "/negotiate")), "MANAGE_SOURCES", null, 502);
    assertThat(audits("SONAR_NEGOTIATED", "FAILURE")).isPositive();
    assertThat(jdbc.sql("SELECT COUNT(*) FROM sonar_coverage WHERE endpoint_id = ?").param(ep).query(Long.class).single()).isZero();
  }

  // ---- access rules ---------------------------------------------------------------------------------------------
  @Test
  void onlySonarEnabledCredentialedEndpointsCanBeUsed() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    long gitlab = source("GITLAB", s.url(), true);
    send(post(path(gitlab, "/negotiate")), "MANAGE_SOURCES", null, 409);
    send(get(path(gitlab, "/links")), "MANAGE_SOURCES", null, 409);
    send(post(path(424242, "/negotiate")), "MANAGE_SOURCES", null, 404);
    send(get(path(424242, "/capabilities")), "MANAGE_SOURCES", null, 404);
    send(get(path(424242, "/projects/k/coverage")), "MANAGE_SOURCES", null, 404);

    long bare = source("SONARQUBE", s.url() + "/bare", false);
    send(post(path(bare, "/negotiate")), "MANAGE_SOURCES", null, 409);
    long off = sonar(s);
    jdbc.sql("UPDATE source_endpoint SET enabled = 0 WHERE id = ?").param(off).update();
    send(post(path(off, "/projects/proj:a/collect")), "MANAGE_SOURCES", null, 409);
    assertThat(s.requests).isEmpty();
  }

  @Test
  void collectingAnUnlinkedProjectIsRefusedBeforeAnyRequest() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    long ep = sonar(s);
    send(post(path(ep, "/projects/unlinked:x/collect")), "MANAGE_SOURCES", null, 409);
    assertThat(s.requests).isEmpty();
  }

  @Test
  void sourceRowsBelongToExactlyOneOfGitlabProjectOrSonarLink() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    long ep = sonar(s);
    link(ep, "owner:k");
    long linkId = jdbc.sql("SELECT id FROM sonar_project_link WHERE endpoint_id = ?").param(ep).query(Long.class).single();
    jdbc.sql("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) VALUES (?, 1, 'g/p', 'ACTIVE')")
        .param(ep).update();
    long gl = jdbc.sql("SELECT id FROM gitlab_project WHERE endpoint_id = ?").param(ep).query(Long.class).single();
    String sql = "INSERT INTO source_object (endpoint_id, project_id, sonar_project_link_id, object_type, external_id) "
        + "VALUES (?, ?, ?, ?, ?)";
    assertThat(jdbc.sql(sql).params(ep, gl, null, "COMMIT", "c1").update()).isOne();
    assertThat(jdbc.sql(sql).params(ep, null, linkId, "SONAR_ISSUE", "i1").update()).isOne();
    assertThatThrownBy(() -> jdbc.sql(sql).params(ep, gl, linkId, "COMMIT", "c2").update())
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> jdbc.sql(sql).params(ep, null, null, "COMMIT", "c3").update())
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> jdbc.sql(sql).params(ep, null, linkId, "OTHER", "c4").update())
        .isInstanceOf(DataIntegrityViolationException.class);

    jdbc.sql("INSERT INTO sonar_cursor (endpoint_id, project_key) VALUES (?, 'owner:k')").param(ep).update();
    long sc = jdbc.sql("SELECT id FROM sonar_cursor WHERE endpoint_id = ?").param(ep).query(Long.class).single();
    jdbc.sql("INSERT INTO source_sync_cursor (endpoint_id, project_id, cursor_type) VALUES (?, ?, 'COMMIT')").params(ep, gl).update();
    long gc = jdbc.sql("SELECT id FROM source_sync_cursor WHERE endpoint_id = ?").param(ep).query(Long.class).single();
    String batch = "INSERT INTO collection_batch (cursor_id, sonar_cursor_id, object_count, started_at, finished_at) "
        + "VALUES (?, ?, 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)";
    assertThat(jdbc.sql(batch).params(gc, null).update()).isOne();
    assertThat(jdbc.sql(batch).params(null, sc).update()).isOne();
    assertThatThrownBy(() -> jdbc.sql(batch).params(gc, sc).update()).isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> jdbc.sql(batch).params(null, null).update()).isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void invalidProjectKeysNeverReachTheNetwork() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    long ep = sonar(s);
    send(post(path(ep, "/projects/bad%20key/collect")), "MANAGE_SOURCES", null, 400);
    send(get(path(ep, "/projects/bad%3Fkey/coverage")), "MANAGE_SOURCES", null, 400);
    assertThat(s.requests).isEmpty();
  }

  @Test
  void reachingTheSonarApiNeedsManageSources() throws Exception {
    SonarStub s = stub("webservices-list.community.json");
    long ep = sonar(s);
    send(post(path(ep, "/negotiate")), "VIEW_ASSESSMENTS", null, 403);
    send(post(path(ep, "/projects/proj:a/collect")), "VIEW_ASSESSMENTS", null, 403);
    send(get(path(ep, "/capabilities")), "OTHER", null, 403);
    send(get(path(ep, "/links")), "OTHER", null, 403);
    send(get(path(ep, "/projects/proj:a/coverage")), "OTHER", null, 403);
    assertThat(s.requests).isEmpty();
  }

  // ---- link API ---------------------------------------------------------------------------------------------------
  static String link(String ref, String key) {
    return "{\"gitlabProjectRef\":\"" + ref + "\",\"sonarProjectKey\":\"" + key + "\"}";
  }

  @Test
  void linkIsCreatedListedAndAudited() throws Exception {
    long ep = sonar(stub("webservices-list.community.json"));
    String ref = gl("grp/app-" + SEQ.incrementAndGet());
    String loc = mvc.perform(as(post(path(ep, "/links")), "MANAGE_SOURCES").content(link(ref, "grp:app")))
        .andExpect(status().isCreated()).andReturn().getResponse().getHeader("Location");
    long id = jdbc.sql("SELECT id FROM sonar_project_link WHERE gitlab_project_ref = ?").param(ref).query(Long.class).single();
    assertThat(loc).isEqualTo("/api/v1/sources/" + ep + "/sonar/links/" + id);
    JsonNode list = JSON.readTree(send(get(path(ep, "/links")), "VIEW_ASSESSMENTS", null, 200));
    assertThat(list).hasSize(1);
    assertThat(list.get(0).path("gitlabProjectRef").asString()).isEqualTo(ref);
    assertThat(list.get(0).path("sonarProjectKey").asString()).isEqualTo("grp:app");
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'SONAR_LINK_CREATED' AND outcome = 'SUCCESS' "
        + "AND actor_name = 'admin' AND target_id = ? AND reason = 'grp:app'").param(ref).query(Long.class).single()).isEqualTo(1);
  }

  @Test
  void ambiguousAndInvalidLinksAreRejected() throws Exception {
    long ep = sonar(stub("webservices-list.community.json"));
    long other = sonar(stub("webservices-list.community.json"));
    String n = String.valueOf(SEQ.incrementAndGet());
    send(post(path(ep, "/links")), "MANAGE_SOURCES", link(gl("g/a" + n), "k:a" + n), 201);
    send(post(path(ep, "/links")), "MANAGE_SOURCES", link("g/a" + n, "k:b" + n), 409); // one GitLab project, two keys
    send(post(path(ep, "/links")), "MANAGE_SOURCES", link(gl("g/b" + n), "k:a" + n), 409); // one key, two projects
    send(post(path(other, "/links")), "MANAGE_SOURCES", link("g/a" + n, "k:a" + n), 201); // same key and project on another server is fine
    send(post(path(ep, "/links")), "MANAGE_SOURCES", link("g/none" + n, "k:n" + n), 400); // not a discovered project
    gl(gl("g/twice" + n));
    send(post(path(ep, "/links")), "MANAGE_SOURCES", link("g/twice" + n, "k:t" + n), 409); // same path on two GitLab sources
    send(post(path(ep, "/links")), "MANAGE_SOURCES", link("g/d" + n, "bad key"), 400);
    send(post(path(ep, "/links")), "MANAGE_SOURCES", link("g/d?" + n, "k:d" + n), 400);
    send(post(path(ep, "/links")), "MANAGE_SOURCES", link("", "k:d"), 400);
    send(post(path(ep, "/links")), "MANAGE_SOURCES", "{}", 400);
    send(post(path(424242, "/links")), "MANAGE_SOURCES", link("g/z", "k:z"), 404);
    assertThat(list(ep)).isEqualTo(1);
  }

  long list(long ep) {
    return jdbc.sql("SELECT COUNT(*) FROM sonar_project_link WHERE endpoint_id = ?").param(ep).query(Long.class).single();
  }

  @Test
  void aDeniedLinkAttemptIsAuditedAndCreatesNothing() throws Exception {
    long ep = sonar(stub("webservices-list.community.json"));
    String url = path(ep, "/links");
    long before = jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'ACCESS_DENIED' AND outcome = 'DENIED' "
        + "AND actor_name = 'admin' AND target_id = ?").param("POST " + url).query(Long.class).single();
    send(post(url), "VIEW_ASSESSMENTS", link("g/denied", "k:denied"), 403);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'ACCESS_DENIED' AND outcome = 'DENIED' "
        + "AND actor_name = 'admin' AND target_id = ?").param("POST " + url).query(Long.class).single()).isEqualTo(before + 1);
    assertThat(list(ep)).isZero();
  }
}
