package com.smg.webhook;

import static com.smg.webhook.WebhookFixtures.SECRET;
import static com.smg.webhook.WebhookFixtures.delivery;
import static com.smg.webhook.WebhookFixtures.endpoint;
import static com.smg.webhook.WebhookFixtures.post;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.http.Cookie;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.json.JsonMapper;

/** T09: the unauthenticated webhook endpoint and secret provisioning over HTTP (threat row 9). */
@SpringBootTest(classes = com.smg.app.SmgApplication.class, properties = "smg.sources.allow-plaintext-http=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WebhookApiTest {
  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired WebhookSecrets secrets;

  long armed() {
    long id = endpoint(jdbc, true);
    secrets.set(id, SECRET, "admin");
    return id;
  }

  long count(String where, Object... params) {
    return jdbc.sql("SELECT COUNT(*) FROM source_event WHERE " + where).params(params).query(Long.class).single();
  }


  Map<String, String> headers(String event, String key) {
    Map<String, String> h = new LinkedHashMap<>();
    if (event != null) {
      h.put("X-Gitlab-Event", event);
    }
    if (key != null) {
      h.put("Idempotency-Key", key);
    }
    return h;
  }

  ResultActions send(MockHttpServletRequestBuilder b) throws Exception {
    return mvc.perform(b); // no session, no CSRF token
  }

  // ---- acceptance ------------------------------------------------------------------------------------------------

  @ParameterizedTest
  @ValueSource(strings = {"push", "tag-push", "merge-request", "note-merge-request", "pipeline", "job", "system-hook-push"})
  void everyFixtureIsAcceptedStoredAndPending(String family) throws Exception {
    long ep = armed();
    send(delivery(ep, family, SECRET)).andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("accepted"));
    assertThat(count("endpoint_id = ? AND process_status = 'RECEIVED' AND external_project_id IS NOT NULL", ep)).isEqualTo(1);
    assertThat(count("endpoint_id = ? AND object_ref IS NOT NULL", ep)).isEqualTo(1); // the body itself is not kept
  }

  @Test
  void onlyTheObjectReferenceOfTheBodyIsKept() throws Exception {
    long ep = armed();
    for (String family : List.of("push", "merge-request", "note-merge-request", "job")) {
      send(delivery(ep, family, SECRET)).andExpect(status().isAccepted());
    }
    assertThat(jdbc.sql("SELECT object_ref FROM source_event WHERE endpoint_id = ? ORDER BY id").param(ep)
        .query(String.class).list()).containsExactly("da1560886d4f094c3e6c9ef40349f7d38b5d27d7", "16", "1244", "1977");
    JsonMapper json = JsonMapper.builder().build();
    assertThat(WebhookReceiver.objectRef(json.readTree("{\"object_attributes\":{\"iid\":\"\",\"id\":true},"
        + "\"checkout_sha\":\"" + "a".repeat(129) + "\"}"))).isNull();
    assertThat(WebhookReceiver.objectRef(json.readTree("{\"checkout_sha\":\"" + "a".repeat(128) + "\"}"))).hasSize(128);
  }

  @Test
  void eventTypeAndProjectAreMapped() throws Exception {
    long ep = armed();
    send(delivery(ep, "push", SECRET)).andExpect(status().isAccepted());
    send(delivery(ep, "merge-request", SECRET)).andExpect(status().isAccepted());
    send(delivery(ep, "job", SECRET)).andExpect(status().isAccepted());
    assertThat(jdbc.sql("SELECT event_type || ':' || external_project_id FROM source_event WHERE endpoint_id = ? ORDER BY id")
        .param(ep).query(String.class).list()).containsExactly("PUSH:15", "MERGE_REQUEST:2", "JOB:380");
  }

  @Test
  void tokenIsNeverStoredOrLogged() throws Exception {
    long ep = armed();
    Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    ListAppender<ILoggingEvent> log = new ListAppender<>();
    log.start();
    Level before = root.getLevel();
    root.addAppender(log);
    root.setLevel(Level.DEBUG);
    try {
      send(delivery(ep, "push", SECRET)).andExpect(status().isAccepted());
      send(delivery(ep, "push", "wrong-" + SECRET)).andExpect(status().isUnauthorized());
      mvc.perform(secretPut(ep, "{\"secret\":\"" + SECRET + "-2\"}")).andExpect(status().isNoContent());
    } finally {
      root.detachAppender(log);
      root.setLevel(before);
    }
    assertThat(log.list.stream().map(ILoggingEvent::getFormattedMessage).toList()).noneMatch(m -> m.contains("whsec-"));
    assertThat(jdbc.sql("SELECT headers_json || COALESCE(object_ref, '') FROM source_event WHERE endpoint_id = ?").param(ep)
        .query(String.class).single()).doesNotContain("whsec-").doesNotContain("Token");
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE reason LIKE '%whsec-%' OR target_id LIKE '%whsec-%'")
        .query(Long.class).single()).isZero();
  }

  @Test
  void onlyAllowListedHeadersAreStored() throws Exception {
    long ep = armed();
    Map<String, String> h = WebhookFixtures.headers("push");
    h.put("Idempotency-Key", UUID.randomUUID().toString());
    h.put("Authorization", "Bearer should-not-be-kept");
    h.put("webhook-timestamp", "1");
    send(post(ep, h, SECRET, WebhookFixtures.payload("push"))).andExpect(status().isAccepted());
    String stored = jdbc.sql("SELECT headers_json FROM source_event WHERE endpoint_id = ?").param(ep).query(String.class).single();
    assertThat(stored).contains("X-Gitlab-Event", "Idempotency-Key", "Push Hook").doesNotContain("Authorization")
        .doesNotContain("webhook-timestamp").doesNotContain("X-Gitlab-Token");
  }

  // ---- authentication --------------------------------------------------------------------------------------------

  @Test
  void wrongOrMissingTokenIs401AuditedAndNotStored() throws Exception {
    long ep = armed();
    send(delivery(ep, "push", "nope")).andExpect(status().isUnauthorized());
    send(delivery(ep, "push", null)).andExpect(status().isUnauthorized());
    send(delivery(ep, "push", SECRET.substring(0, SECRET.length() - 1))).andExpect(status().isUnauthorized());
    assertThat(count("endpoint_id = ?", ep)).isZero();
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'WEBHOOK_REJECTED' AND outcome = 'DENIED' "
        + "AND category = 'SECURITY' AND target_id = ? AND reason = 'invalid token'").param(String.valueOf(ep))
        .query(Long.class).single()).isEqualTo(1); // one row per client, endpoint and minute
  }

  @Test
  void unknownEndpointNoSecretAndDisabledEndpointAreIndistinguishable() throws Exception {
    long unknown = 987_654_321L;
    long noSecret = endpoint(jdbc, true);
    long disabled = endpoint(jdbc, false);
    secrets.set(disabled, SECRET, "admin");
    for (long ep : new long[] {unknown, noSecret, disabled}) {
      send(delivery(ep, "push", SECRET)).andExpect(status().isUnauthorized())
          .andExpect(content().string(org.hamcrest.Matchers.containsString("Invalid webhook credentials")));
    }
  }

  @Test
  void sessionAndCsrfAreNotNeededButOtherApiPathsStillAre() throws Exception {
    long ep = armed();
    send(delivery(ep, "push", SECRET)).andExpect(status().isAccepted()); // anonymous, no CSRF token
    mvc.perform(get("/api/v1/sources/" + ep + "/webhook-secret")).andExpect(status().isUnauthorized());
  }

  // ---- allow-list, size, validation ------------------------------------------------------------------------------

  @Test
  void unknownOrMissingEventIs202IgnoredAndNotStored() throws Exception {
    long ep = armed();
    send(post(ep, headers("Wiki Page Hook", "k-" + UUID.randomUUID()), SECRET, "{}")).andExpect(status().isAccepted())
        .andExpect(jsonPath("$.status").value("ignored"));
    send(post(ep, headers(null, "k-" + UUID.randomUUID()), SECRET, "{}")).andExpect(status().isAccepted())
        .andExpect(jsonPath("$.status").value("ignored"));
    assertThat(count("endpoint_id = ?", ep)).isZero();
  }

  @Test
  void bodyAtTheLimitIsAcceptedOneByteMoreIs413() throws Exception {
    long ep = armed();
    String head = "{\"project_id\":1,\"pad\":\"";
    String at = head + "x".repeat(1_048_576 - head.length() - 2) + "\"}";
    assertThat(at).hasSize(1_048_576);
    send(post(ep, headers("Push Hook", "k-" + UUID.randomUUID()), SECRET, at)).andExpect(status().isAccepted());
    send(post(ep, headers("Push Hook", "k-" + UUID.randomUUID()), SECRET, at + " ")).andExpect(status().isPayloadTooLarge());
    assertThat(count("endpoint_id = ?", ep)).isEqualTo(1);
  }

  @Test
  void bodyMustBeAJsonObject() throws Exception {
    long ep = armed();
    for (String bad : List.of("not json", "[1]", "")) {
      send(post(ep, headers("Push Hook", "k-" + UUID.randomUUID()), SECRET, bad)).andExpect(status().isBadRequest());
    }
    assertThat(count("endpoint_id = ?", ep)).isZero();
  }

  @Test
  void projectIdComesFromProjectObjectThenProjectIdElseNull() throws Exception {
    long ep = armed();
    String[] bodies = {"{\"project\":{\"id\":7},\"project_id\":8}", "{\"project\":{},\"project_id\":8}",
        "{\"project\":{\"id\":\"7\"},\"project_id\":\"x\"}"};
    for (String b : bodies) {
      send(post(ep, headers("Push Hook", "k-" + UUID.randomUUID()), SECRET, b)).andExpect(status().isAccepted());
    }
    assertThat(jdbc.sql("SELECT COALESCE(CAST(external_project_id AS VARCHAR(20)), 'none') FROM source_event "
        + "WHERE endpoint_id = ? ORDER BY id").param(ep).query(String.class).list()).containsExactly("7", "8", "none");
  }

  // ---- idempotency -----------------------------------------------------------------------------------------------

  @Test
  void duplicateIs200WithNoNewRow() throws Exception {
    long ep = armed();
    Map<String, String> h = headers("Push Hook", "dup-" + UUID.randomUUID());
    send(post(ep, h, SECRET, "{\"project_id\":1}")).andExpect(status().isAccepted());
    send(post(ep, h, SECRET, "{\"project_id\":1}")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("duplicate"));
    assertThat(count("endpoint_id = ?", ep)).isEqualTo(1);
  }

  @Test
  void theSameKeyOnAnotherEndpointIsANewEvent() throws Exception {
    long a = armed();
    long b = armed();
    String body = "{\"project_id\":1,\"n\":\"" + UUID.randomUUID() + "\"}"; // body-hash key
    send(post(a, headers("Push Hook", null), SECRET, body)).andExpect(status().isAccepted());
    send(post(b, headers("Push Hook", null), SECRET, body)).andExpect(status().isAccepted());
    assertThat(count("idempotency_key = ?", com.smg.ingest.gitlab.GitLabCollector.digest("SHA-256", body))).isEqualTo(2);
  }

  @Test
  void keyFallsBackFromIdempotencyKeyToEventUuidToBodyHash() throws Exception {
    long ep = armed();
    String uuid = "uuid-" + UUID.randomUUID();
    Map<String, String> blankKey = headers("Push Hook", " ");
    blankKey.put("X-Gitlab-Event-UUID", uuid);
    send(post(ep, blankKey, SECRET, "{\"project_id\":1}")).andExpect(status().isAccepted());
    Map<String, String> noKey = headers("Push Hook", null);
    String body = "{\"project_id\":1,\"n\":\"" + UUID.randomUUID() + "\"}";
    send(post(ep, noKey, SECRET, body)).andExpect(status().isAccepted());
    send(post(ep, noKey, SECRET, body)).andExpect(status().isOk());
    Map<String, String> bothBlank = headers("Push Hook", " ");
    bothBlank.put("X-Gitlab-Event-UUID", " ");
    String blankBody = "{\"project_id\":1,\"b\":\"" + UUID.randomUUID() + "\"}";
    send(post(ep, bothBlank, SECRET, blankBody)).andExpect(status().isAccepted());
    assertThat(count("idempotency_key = ?", com.smg.ingest.gitlab.GitLabCollector.digest("SHA-256", blankBody))).isEqualTo(1);
    assertThat(count("idempotency_key = ?", uuid)).isEqualTo(1);
    assertThat(count("idempotency_key = ?", com.smg.ingest.gitlab.GitLabCollector.digest("SHA-256", body))).isEqualTo(1);
  }

  @Test
  void keyLengthIsBoundedAt128() throws Exception {
    long ep = armed();
    send(post(ep, headers("Push Hook", "k".repeat(128)), SECRET, "{}")).andExpect(status().isAccepted());
    send(post(ep, headers("Push Hook", "k".repeat(129)), SECRET, "{}")).andExpect(status().isBadRequest());
  }

  // ---- provisioning ----------------------------------------------------------------------------------------------

  MockHttpServletRequestBuilder secretPut(long id, String json, String... permissions) {
    return put("/api/v1/sources/" + id + "/webhook-secret").content(json).contentType(MediaType.APPLICATION_JSON)
        .with(user("admin").authorities(java.util.Arrays.stream(permissions.length == 0 ? new String[] {"MANAGE_SOURCES"} : permissions)
            .map(p -> (org.springframework.security.core.GrantedAuthority) () -> p).toList()))
        .cookie(new Cookie("XSRF-TOKEN", "t")).header("X-XSRF-TOKEN", "t");
  }

  @Test
  void secretIsSealedWriteOnlyRotatableAndAudited() throws Exception {
    long ep = endpoint(jdbc, true);
    mvc.perform(secretPut(ep, "{\"secret\":\"" + SECRET + "\"}")).andExpect(status().isNoContent());
    byte[] blob = jdbc.sql("SELECT webhook_secret_ciphertext FROM source_endpoint WHERE id = ?").param(ep).query(byte[].class).single();
    assertThat(blob).hasSize(12 + SECRET.length() + 16);
    assertThat(new String(blob, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain(SECRET);
    mvc.perform(get("/api/v1/sources/" + ep + "/webhook-secret").with(user("admin").authorities(() -> "MANAGE_SOURCES")))
        .andExpect(status().isOk()).andExpect(jsonPath("$.configured").value(true))
        .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(SECRET))));
    send(delivery(ep, "push", SECRET)).andExpect(status().isAccepted());

    String rotated = SECRET + "-rotated";
    mvc.perform(secretPut(ep, "{\"secret\":\"" + rotated + "\"}")).andExpect(status().isNoContent());
    send(delivery(ep, "push", SECRET)).andExpect(status().isUnauthorized());
    send(delivery(ep, "push", rotated)).andExpect(status().isAccepted());
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'WEBHOOK_SECRET_SET' AND category = 'CONFIG' "
        + "AND outcome = 'SUCCESS' AND actor_name = 'admin' AND target_id = ? AND reason = 'secret replaced; keyId k1'")
        .param(String.valueOf(ep)).query(Long.class).single()).isEqualTo(2);
  }

  @Test
  void unconfiguredEndpointReportsFalse() throws Exception {
    long ep = endpoint(jdbc, true);
    mvc.perform(get("/api/v1/sources/" + ep + "/webhook-secret").with(user("admin").authorities(() -> "MANAGE_SOURCES")))
        .andExpect(status().isOk()).andExpect(jsonPath("$.configured").value(false));
  }

  @Test
  void provisioningNeedsManageSourcesAndAValidGitlabEndpointAndSecret() throws Exception {
    long ep = endpoint(jdbc, true);
    mvc.perform(secretPut(ep, "{\"secret\":\"" + SECRET + "\"}", "VIEW_ASSESSMENTS")).andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/sources/" + ep + "/webhook-secret").with(user("v").authorities(() -> "VIEW_ASSESSMENTS")))
        .andExpect(status().isForbidden());
    mvc.perform(secretPut(ep, "{\"secret\":\"short\"}")).andExpect(status().isBadRequest());
    mvc.perform(secretPut(ep, "{\"secret\":\" \"}")).andExpect(status().isBadRequest());
    mvc.perform(secretPut(987_654_321L, "{\"secret\":\"" + SECRET + "\"}")).andExpect(status().isNotFound());
    mvc.perform(get("/api/v1/sources/987654321/webhook-secret").with(user("admin").authorities(() -> "MANAGE_SOURCES")))
        .andExpect(status().isNotFound());
    jdbc.sql("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('SONARQUBE', 'sq-wh', 'https://sq-wh.example')").update();
    long sonar = jdbc.sql("SELECT id FROM source_endpoint WHERE name = 'sq-wh'").query(Long.class).single();
    mvc.perform(secretPut(sonar, "{\"secret\":\"" + SECRET + "\"}")).andExpect(status().isNotFound());
  }

  @Test
  void secretRequestBodyToStringIsProtected() {
    assertThat(new WebhookSecretController.Secret(SECRET)).hasToString("Secret[PROTECTED]");
  }

  @Test
  void inboxViewIsNewestFirstBoundedMetadataOnlyAndNeedsManageSources() throws Exception {
    long ep = armed();
    for (int i = 0; i < 3; i++) {
      send(delivery(ep, "push", SECRET)).andExpect(status().isAccepted());
    }
    var manage = user("admin").authorities(() -> "MANAGE_SOURCES");
    mvc.perform(get("/api/v1/sources/" + ep + "/webhook-events").with(manage)).andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(3)).andExpect(jsonPath("$[0].eventType").value("PUSH"))
        .andExpect(jsonPath("$[0].processStatus").value("RECEIVED")).andExpect(jsonPath("$[0].payload").doesNotExist())
        .andExpect(jsonPath("$[0].id").value(org.hamcrest.Matchers.greaterThan(
            jdbc.sql("SELECT MIN(id) FROM source_event WHERE endpoint_id = ?").param(ep).query(Integer.class).single())));
    mvc.perform(get("/api/v1/sources/" + ep + "/webhook-events?limit=2").with(manage))
        .andExpect(jsonPath("$.length()").value(2));
    mvc.perform(get("/api/v1/sources/" + ep + "/webhook-events?limit=0").with(manage))
        .andExpect(jsonPath("$.length()").value(1));
    mvc.perform(get("/api/v1/sources/" + ep + "/webhook-events?limit=100000").with(manage))
        .andExpect(jsonPath("$.length()").value(3));
    mvc.perform(get("/api/v1/sources/" + ep + "/webhook-events").with(user("v").authorities(() -> "VIEW_ASSESSMENTS")))
        .andExpect(status().isForbidden());
  }
}
