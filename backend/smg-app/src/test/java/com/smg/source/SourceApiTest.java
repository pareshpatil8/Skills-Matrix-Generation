package com.smg.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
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

/** T06 boundary: credential aliases and source endpoints over HTTP, RBAC, audit, no secret leakage. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class, properties = "smg.sources.allow-plaintext-http=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SourceApiTest {
  static final String SECRET = "glpat-TOP-SECRET-value";
  static final AtomicInteger SEQ = new AtomicInteger();

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired CredentialService credentials;

  static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, String... permissions) {
    Cookie[] cookies = {new Cookie("XSRF-TOKEN", "t")};
    return b.with(user("admin").authorities(java.util.Arrays.stream(permissions)
        .map(p -> (org.springframework.security.core.GrantedAuthority) () -> p).toList())).cookie(cookies)
        .header("X-XSRF-TOKEN", "t").contentType(MediaType.APPLICATION_JSON);
  }

  ResultActions manage(MockHttpServletRequestBuilder b) throws Exception {
    return mvc.perform(as(b, "MANAGE_SOURCES"));
  }

  ResultActions manage(MockHttpServletRequestBuilder b, String json) throws Exception {
    return mvc.perform(as(b, "MANAGE_SOURCES").content(json));
  }

  static String n(String prefix) {
    return prefix + SEQ.incrementAndGet() + "-" + System.nanoTime() % 100000;
  }

  long newCredential(String alias) throws Exception {
    String loc = manage(post("/api/v1/credentials"), "{\"alias\":\"" + alias + "\",\"secret\":\"" + SECRET + "\"}")
        .andExpect(status().isCreated()).andReturn().getResponse().getHeader("Location");
    return Long.parseLong(loc.substring(loc.lastIndexOf('/') + 1));
  }

  long newSource(String name, String kind, String url, Long alias) throws Exception {
    String loc = manage(post("/api/v1/sources"), "{\"kind\":\"" + kind + "\",\"name\":\"" + name + "\",\"baseUrl\":\"" + url
        + "\",\"credentialAliasId\":" + alias + (alias == null ? "" : ",\"secret\":\"" + SECRET + "\"") + ",\"enabled\":true}")
        .andExpect(status().isCreated()).andReturn().getResponse().getHeader("Location");
    return Long.parseLong(loc.substring(loc.lastIndexOf('/') + 1));
  }

  java.util.List<String> reasons(String action, String target) {
    return jdbc.sql("SELECT reason FROM audit_event WHERE action = ? AND target_id = ? ORDER BY id").params(action, target)
        .query(String.class).list();
  }

  long audits(String action, String target) {
    return jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = ? AND target_id = ? AND category = 'CONFIG' "
        + "AND actor_name = 'admin' AND outcome = 'SUCCESS'").params(action, target).query(Long.class).single();
  }

  // ---- credentials ---------------------------------------------------------------------------------------------

  @Test
  void credentialIsStoredEncryptedListedWithoutSecretAndAudited() throws Exception {
    String alias = n("cred");
    long id = newCredential(alias);
    byte[] blob = jdbc.sql("SELECT secret_ciphertext FROM credential_alias WHERE id = ?").param(id).query(byte[].class).single();
    assertThat(blob).hasSize(12 + SECRET.length() + 16);
    assertThat(new String(blob, StandardCharsets.ISO_8859_1)).doesNotContain(SECRET);
    assertThat(credentials.secret(id)).isEqualTo(SECRET);
    assertThat(jdbc.sql("SELECT created_by FROM credential_alias WHERE id = ?").param(id).query(Long.class).single())
        .isEqualTo(jdbc.sql("SELECT id FROM app_user WHERE username = 'admin'").query(Long.class).single());

    manage(get("/api/v1/credentials")).andExpect(status().isOk())
        .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(SECRET))))
        .andExpect(jsonPath("$[?(@.alias=='" + alias + "')].keyId").value("k1"))
        .andExpect(jsonPath("$[?(@.alias=='" + alias + "')].secret").isEmpty())
        .andExpect(jsonPath("$[?(@.alias=='" + alias + "')].rotatedAt").value(org.hamcrest.Matchers.contains((Object) null)));
    assertThat(audits("CREDENTIAL_CREATED", alias)).isEqualTo(1);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE reason LIKE ? OR target_id LIKE ?").params("%" + SECRET + "%",
        "%" + SECRET + "%").query(Long.class).single()).isZero();
  }

  @Test
  void credentialValidationAndDuplicates() throws Exception {
    String alias = n("dup");
    newCredential(alias);
    manage(post("/api/v1/credentials"), "{\"alias\":\"" + alias + "\",\"secret\":\"x\"}").andExpect(status().isConflict());
    manage(post("/api/v1/credentials"), "{\"alias\":\"bad alias!\",\"secret\":\"x\"}").andExpect(status().isBadRequest());
    manage(post("/api/v1/credentials"), "{\"alias\":\"" + n("a") + "\",\"secret\":\" \"}").andExpect(status().isBadRequest());
    manage(post("/api/v1/credentials"), "{\"alias\":\"\",\"secret\":\"x\"}").andExpect(status().isBadRequest());
  }

  @Test
  void rotateReplacesSecretStampsRotationAndAudits() throws Exception {
    String alias = n("rot");
    long id = newCredential(alias);
    byte[] before = jdbc.sql("SELECT secret_ciphertext FROM credential_alias WHERE id = ?").param(id).query(byte[].class).single();
    manage(put("/api/v1/credentials/" + id + "/secret"), "{\"secret\":\"brand-new\"}").andExpect(status().isNoContent());
    assertThat(credentials.secret(id)).isEqualTo("brand-new");
    assertThat(jdbc.sql("SELECT secret_ciphertext FROM credential_alias WHERE id = ?").param(id).query(byte[].class).single())
        .isNotEqualTo(before);
    assertThat(jdbc.sql("SELECT rotated_at FROM credential_alias WHERE id = ?").param(id).query(Object.class).single()).isNotNull();
    assertThat(jdbc.sql("SELECT row_version FROM credential_alias WHERE id = ?").param(id).query(Long.class).single()).isEqualTo(1);
    assertThat(audits("CREDENTIAL_ROTATED", alias)).isEqualTo(1);
    assertThat(reasons("CREDENTIAL_ROTATED", alias)).containsExactly("secret replaced; keyId k1 -> k1");
    manage(put("/api/v1/credentials/" + id + "/secret"), "{\"secret\":\"\"}").andExpect(status().isBadRequest());
    manage(put("/api/v1/credentials/999999/secret"), "{\"secret\":\"x\"}").andExpect(status().isNotFound());
  }

  @Test
  void deleteRefusedWhileInUseThenAllowed() throws Exception {
    String alias = n("del");
    long id = newCredential(alias);
    long source = newSource(n("src"), "GITLAB", "https://gitlab.example.com/" + n("p"), id);
    manage(delete("/api/v1/credentials/" + id)).andExpect(status().isConflict());
    assertThat(credentials.exists(id)).isTrue();
    manage(delete("/api/v1/sources/" + source)).andExpect(status().isNoContent());
    manage(delete("/api/v1/credentials/" + id)).andExpect(status().isNoContent());
    assertThat(credentials.exists(id)).isFalse();
    assertThat(audits("CREDENTIAL_DELETED", alias)).isEqualTo(1);
    manage(delete("/api/v1/credentials/" + id)).andExpect(status().isNotFound());
  }

  @Test
  void requestBodiesNeverPrintTheSecret() {
    assertThat(new CredentialController.Create("a", SECRET).toString()).contains("a").doesNotContain(SECRET);
    assertThat(new CredentialController.Rotate(SECRET).toString()).contains("Rotate").doesNotContain(SECRET);
    assertThat(new SourceController.Create(SourceService.Kind.GITLAB, "n", "https://u", 5L, SECRET, true).toString())
        .isEqualTo("Create[kind=GITLAB, name=n, baseUrl=https://u, credentialAliasId=5, secret=[PROTECTED], enabled=true]");
    assertThat(new SourceController.Update("n", "https://u", 5L, SECRET, false).toString())
        .isEqualTo("Update[name=n, baseUrl=https://u, credentialAliasId=5, secret=[PROTECTED], enabled=false]");
  }

  @Test
  void credentialsNeedManageSources() throws Exception {
    mvc.perform(as(get("/api/v1/credentials"), "VIEW_ASSESSMENTS")).andExpect(status().isForbidden());
    mvc.perform(as(post("/api/v1/credentials"), "VIEW_ASSESSMENTS").content("{\"alias\":\"x\",\"secret\":\"y\"}"))
        .andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/credentials")).andExpect(status().is4xxClientError());
  }

  // ---- sources -------------------------------------------------------------------------------------------------

  @Test
  void sourceCrudWithPlaintextWarningAndAudit() throws Exception {
    long cred = newCredential(n("c"));
    String name = n("gl");
    long id = newSource(name, "GITLAB", "HTTPS://GitLab.Example.com/", cred);
    long plain = newSource(n("sq"), "SONARQUBE", "http://sonar.example.com:9000", null);
    assertThat(audits("SOURCE_CREATED", name)).isEqualTo(1);
    String loc = manage(post("/api/v1/sources"), "{\"kind\":\"GITLAB\",\"name\":\"" + n("off") + "\",\"baseUrl\":\"https://off.example.com\","
        + "\"enabled\":false}").andExpect(status().isCreated()).andReturn().getResponse().getHeader("Location");
    manage(get(loc)).andExpect(jsonPath("$.enabled").value(false));

    manage(get("/api/v1/sources/" + id)).andExpect(status().isOk()).andExpect(jsonPath("$.baseUrl").value("https://gitlab.example.com"))
        .andExpect(jsonPath("$.kind").value("GITLAB")).andExpect(jsonPath("$.plaintextHttp").value(false))
        .andExpect(jsonPath("$.credentialAliasId").value(cred)).andExpect(jsonPath("$.enabled").value(true))
        .andExpect(jsonPath("$.credentialAlias").isString());
    manage(get("/api/v1/sources/" + plain)).andExpect(jsonPath("$.plaintextHttp").value(true))
        .andExpect(jsonPath("$.credentialAliasId").doesNotExist());
    mvc.perform(as(get("/api/v1/sources"), "VIEW_ASSESSMENTS")).andExpect(status().isOk())
        .andExpect(jsonPath("$[?(@.id==" + id + ")]").exists()).andExpect(jsonPath("$[?(@.id==" + plain + ")]").exists());
    mvc.perform(as(get("/api/v1/sources/" + id), "VIEW_ASSESSMENTS")).andExpect(status().isOk());

    manage(put("/api/v1/sources/" + id), "{\"name\":\"" + name + "-x\",\"baseUrl\":\"https://gitlab.example.com\","
        + "\"credentialAliasId\":null,\"enabled\":false}").andExpect(status().isNoContent());
    manage(get("/api/v1/sources/" + id)).andExpect(jsonPath("$.name").value(name + "-x"))
        .andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.credentialAliasId").doesNotExist());
    assertThat(reasons("SOURCE_UPDATED", name + "-x")).containsExactly("name " + name + " -> " + name + "-x",
        "credentialAliasId " + cred + " -> null", "enabled true -> false");
    manage(put("/api/v1/sources/" + id), "{\"name\":\"" + name + "-x\",\"baseUrl\":\"https://gitlab.example.com\","
        + "\"enabled\":false}").andExpect(status().isNoContent());
    assertThat(reasons("SOURCE_UPDATED", name + "-x")).hasSize(4).last().isNull();

    manage(delete("/api/v1/sources/" + id)).andExpect(status().isNoContent());
    assertThat(audits("SOURCE_DELETED", name + "-x")).isEqualTo(1);
    manage(get("/api/v1/sources/" + id)).andExpect(status().isNotFound());
  }

  /** R1 Sev2: re-sending the alias id is not enough; the secret itself must come with the new URL. */
  @Test
  void changingTheBaseUrlNeedsTheSecretAndIsAuditedOldToNew() throws Exception {
    long cred = newCredential(n("c"));
    String name = n("gl");
    String oldUrl = "https://old.example.com/" + n("p");
    long id = newSource(name, "GITLAB", oldUrl, cred);
    String newUrl = "https://evil.example.com/" + n("p");
    String body = "{\"name\":\"" + name + "\",\"baseUrl\":\"" + newUrl + "\",\"enabled\":true%s}";
    manage(put("/api/v1/sources/" + id), body.formatted("")).andExpect(status().isBadRequest());
    manage(put("/api/v1/sources/" + id), body.formatted(",\"credentialAliasId\":null,\"secret\":\"s\""))
        .andExpect(status().isBadRequest());
    manage(put("/api/v1/sources/" + id), body.formatted(",\"credentialAliasId\":" + cred))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value(
            "Binding a credential alias to a base URL requires its secret"));
    manage(put("/api/v1/sources/" + id), body.formatted(",\"credentialAliasId\":" + cred + ",\"secret\":\"  \""))
        .andExpect(status().isBadRequest());
    manage(get("/api/v1/sources/" + id)).andExpect(jsonPath("$.baseUrl").value(oldUrl));
    assertThat(credentials.secret(cred)).isEqualTo(SECRET);

    manage(put("/api/v1/sources/" + id), body.formatted(",\"credentialAliasId\":" + cred + ",\"secret\":\"new-host-token\""))
        .andExpect(status().isNoContent());
    manage(get("/api/v1/sources/" + id)).andExpect(jsonPath("$.baseUrl").value(newUrl));
    assertThat(credentials.secret(cred)).isEqualTo("new-host-token");
    assertThat(reasons("SOURCE_UPDATED", name)).containsExactly("baseUrl " + oldUrl + " -> " + newUrl);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE reason LIKE '%new-host-token%'").query(Long.class).single()).isZero();
  }

  @Test
  void bindingAnAliasNeedsItsSecretOnCreateAndOnAliasChange() throws Exception {
    long a = newCredential(n("c"));
    long b = newCredential(n("c"));
    String create = "{\"kind\":\"GITLAB\",\"name\":\"%s\",\"baseUrl\":\"https://h.example.com/%s\",%s\"enabled\":true}";
    manage(post("/api/v1/sources"), create.formatted(n("x"), n("p"), "\"credentialAliasId\":" + a + ","))
        .andExpect(status().isBadRequest());
    manage(post("/api/v1/sources"), create.formatted(n("x"), n("p"), "\"secret\":\"s\","))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("A secret needs a credential alias"));
    manage(post("/api/v1/sources"), create.formatted(n("x"), n("p"), "\"secret\":\"\","))
        .andExpect(status().isCreated());

    String name = n("gl");
    String url = "https://h.example.com/" + n("p");
    long id = newSource(name, "GITLAB", url, a);
    String upd = "{\"name\":\"" + name + "\",\"baseUrl\":\"" + url + "\",\"credentialAliasId\":%s,\"enabled\":true}";
    manage(put("/api/v1/sources/" + id), upd.formatted(b)).andExpect(status().isBadRequest());
    manage(put("/api/v1/sources/" + id), upd.formatted(a)).andExpect(status().isNoContent()); // unchanged binding
    assertThat(reasons("SOURCE_UPDATED", name)).containsExactly((String) null);
    manage(put("/api/v1/sources/" + id), upd.formatted(b + ",\"secret\":\"b-token\"")).andExpect(status().isNoContent());
    assertThat(credentials.secret(b)).isEqualTo("b-token");
    assertThat(reasons("SOURCE_UPDATED", name)).last().isEqualTo("credentialAliasId " + a + " -> " + b);
  }

  @Test
  void ciphertextCopiedToAnotherAliasDoesNotOpen() throws Exception {
    long a = newCredential(n("c"));
    long b = newCredential(n("c"));
    jdbc.sql("UPDATE credential_alias SET secret_ciphertext = (SELECT secret_ciphertext FROM credential_alias WHERE id = ?) "
        + "WHERE id = ?").params(a, b).update();
    assertThat(credentials.secret(a)).isEqualTo(SECRET);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> credentials.secret(b)).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void sourceValidationConflictsAndMissingRows() throws Exception {
    long cred = newCredential(n("c"));
    String name = n("gl");
    String url = "https://a.example.com/" + n("p");
    long id = newSource(name, "GITLAB", url, cred);
    long other = newSource(n("gl"), "GITLAB", "https://b.example.com/" + n("p"), cred);
    String create = "{\"kind\":\"GITLAB\",\"name\":\"%s\",\"baseUrl\":\"%s\",\"credentialAliasId\":%s,\"secret\":\"s\","
        + "\"enabled\":true}";
    manage(post("/api/v1/sources"), create.formatted(name, "https://c.example.com/x", cred)).andExpect(status().isConflict());
    manage(post("/api/v1/sources"), create.formatted(n("x"), url, cred)).andExpect(status().isConflict());
    manage(post("/api/v1/sources"), create.formatted(n("x"), "https://c.example.com/y", 999999)).andExpect(status().isBadRequest());
    manage(post("/api/v1/sources"), create.formatted(n("x"), "ftp://c.example.com", cred)).andExpect(status().isBadRequest());
    manage(post("/api/v1/sources"), create.formatted("", "https://c.example.com", cred)).andExpect(status().isBadRequest());
    manage(post("/api/v1/sources"), "{\"name\":\"n\",\"baseUrl\":\"https://c.example.com\",\"enabled\":true}")
        .andExpect(status().isBadRequest());
    manage(post("/api/v1/sources"), create.formatted(n("x"), "https://c.example.com/" + "p".repeat(200), cred))
        .andExpect(status().isBadRequest());

    String upd = "{\"name\":\"%s\",\"baseUrl\":\"%s\",\"credentialAliasId\":%s,\"secret\":\"s\",\"enabled\":true}";
    manage(put("/api/v1/sources/" + other), upd.formatted(name, url, cred)).andExpect(status().isConflict());
    manage(put("/api/v1/sources/" + id), upd.formatted(name, url, 999999)).andExpect(status().isBadRequest());
    manage(put("/api/v1/sources/" + id), upd.formatted(name, "http://x", cred)).andExpect(status().isNoContent());
    manage(put("/api/v1/sources/999999"), upd.formatted(name, url, cred)).andExpect(status().isNotFound());
    manage(delete("/api/v1/sources/999999")).andExpect(status().isNotFound());
    manage(post("/api/v1/sources/999999/test")).andExpect(status().isNotFound());
  }

  @Test
  void sourceWritesNeedManageSources() throws Exception {
    String body = "{\"kind\":\"GITLAB\",\"name\":\"n\",\"baseUrl\":\"https://h\",\"enabled\":true}";
    mvc.perform(as(post("/api/v1/sources"), "VIEW_ASSESSMENTS").content(body)).andExpect(status().isForbidden());
    mvc.perform(as(put("/api/v1/sources/1"), "VIEW_ASSESSMENTS").content(body)).andExpect(status().isForbidden());
    mvc.perform(as(delete("/api/v1/sources/1"), "VIEW_ASSESSMENTS")).andExpect(status().isForbidden());
    mvc.perform(as(post("/api/v1/sources/1/test"), "VIEW_ASSESSMENTS")).andExpect(status().isForbidden());
    mvc.perform(as(get("/api/v1/sources"), "EXPORT_REPORTS")).andExpect(status().isForbidden());
    mvc.perform(as(get("/api/v1/sources/1"), "EXPORT_REPORTS")).andExpect(status().isForbidden());
  }

  // ---- project scope (T38, PR-F003) ---------------------------------------------------------------------------

  @Test
  void scopeIsNormalisedStoredReadAndAuditedOldToNew() throws Exception {
    String name = n("scope");
    long id = newSource(name, "GITLAB", "https://" + name + ".example.com", null);
    manage(get("/api/v1/sources/" + id)).andExpect(jsonPath("$.projectInclude").isEmpty())
        .andExpect(jsonPath("$.projectExclude").isEmpty());
    manage(put("/api/v1/sources/" + id + "/scope"),
        "{\"include\":[\" Team-A/ \",\"team-a\",\"\",\"b/c.d_e//\"],\"exclude\":[\"x\"]}").andExpect(status().isNoContent());
    manage(get("/api/v1/sources/" + id)).andExpect(jsonPath("$.projectInclude[0]").value("team-a"))
        .andExpect(jsonPath("$.projectInclude[1]").value("b/c.d_e")).andExpect(jsonPath("$.projectInclude.length()").value(2))
        .andExpect(jsonPath("$.projectExclude[0]").value("x"));
    assertThat(jdbc.sql("SELECT project_include FROM source_endpoint WHERE id = ?").param(id).query(String.class).single())
        .isEqualTo("team-a,b/c.d_e");
    manage(put("/api/v1/sources/" + id + "/scope"), "{\"include\":[\"team-a\"],\"exclude\":[\"x\"]}")
        .andExpect(status().isNoContent());
    assertThat(reasons("SOURCE_SCOPE_UPDATED", name)).containsExactly(
        "projectInclude 0 rules sha256:" + sha("") + " -> 2 rules sha256:" + sha("team-a,b/c.d_e"),
        "projectExclude 0 rules sha256:" + sha("") + " -> 1 rules sha256:" + sha("x"),
        "projectInclude 2 rules sha256:" + sha("team-a,b/c.d_e") + " -> 1 rules sha256:" + sha("team-a"));
    // legacy hand-written setting (comma or newline separated, blanks) reads back as a clean list
    jdbc.sql("UPDATE source_endpoint SET project_include = ' a , \n b,,' WHERE id = ?").param(id).update();
    manage(get("/api/v1/sources/" + id)).andExpect(jsonPath("$.projectInclude.length()").value(2))
        .andExpect(jsonPath("$.projectInclude[0]").value("a")).andExpect(jsonPath("$.projectInclude[1]").value("b"));
    manage(put("/api/v1/sources/" + id + "/scope"), "{\"include\":[],\"exclude\":[\"x\"]}").andExpect(status().isNoContent());
    assertThat(reasons("SOURCE_SCOPE_UPDATED", name)).last()
        .isEqualTo("projectInclude 2 rules sha256:" + sha("a,b") + " -> 0 rules sha256:" + sha(""));
  }

  static String sha(String joined) {
    return com.smg.ingest.gitlab.GitLabCollector.digest("SHA-256", joined);
  }

  @Test
  void scopeValidationAndMissingOrNonGitLabSources() throws Exception {
    long id = newSource(n("scopev"), "GITLAB", "https://scopev" + SEQ.get() + ".example.com", null);
    String url = "/api/v1/sources/" + id + "/scope";
    for (String bad : new String[] {"a b", "a//b", "/a", "a*", "g/**", "../x", ".a", "-a", "a/.b", "a\\b"}) {
      manage(put(url), "{\"include\":[\"" + bad.replace("\\", "\\\\") + "\"],\"exclude\":[]}").andExpect(status().isBadRequest());
      manage(put(url), "{\"include\":[],\"exclude\":[\"" + bad.replace("\\", "\\\\") + "\"]}").andExpect(status().isBadRequest());
    }
    // the joined list must fit the 4000-character column: 19 rules of 200 plus one of 181 is exactly 4000
    StringBuilder many = new StringBuilder();
    for (int i = 0; i < 19; i++) {
      many.append('"').append(String.valueOf((char) ('a' + i)).repeat(200)).append("\",");
    }
    manage(put(url), "{\"include\":[" + many + "\"" + "t".repeat(182) + "\"],\"exclude\":[]}").andExpect(status().isBadRequest());
    manage(put(url), "{\"include\":[" + many + "\"" + "t".repeat(181) + "\"],\"exclude\":[]}").andExpect(status().isNoContent());
    assertThat(jdbc.sql("SELECT LENGTH(project_include) FROM source_endpoint WHERE id = ?").param(id).query(Integer.class)
        .single()).isEqualTo(4000);
    manage(put(url), "{\"include\":[\"" + "a".repeat(201) + "\"],\"exclude\":[]}").andExpect(status().isBadRequest());
    manage(put(url), "{\"include\":[null],\"exclude\":[]}").andExpect(status().isBadRequest());
    manage(put(url), "{\"include\":[]}").andExpect(status().isBadRequest());
    manage(put(url), "{\"exclude\":[]}").andExpect(status().isBadRequest());
    manage(put(url), "{\"include\":[" + "\"a\",".repeat(100) + "\"a\"],\"exclude\":[]}").andExpect(status().isBadRequest());
    manage(put("/api/v1/sources/999999/scope"), "{\"include\":[],\"exclude\":[]}").andExpect(status().isNotFound());
    long sonar = newSource(n("scopes"), "SONARQUBE", "https://scopes.example.com", null);
    manage(put("/api/v1/sources/" + sonar + "/scope"), "{\"include\":[],\"exclude\":[]}").andExpect(status().isBadRequest());
    manage(put("/api/v1/sources/" + sonar + "/scope"), "{\"include\":[\"a\"],\"exclude\":[]}").andExpect(status().isBadRequest());
  }

  @Test
  void scopeWritesNeedManageSources() throws Exception {
    mvc.perform(as(put("/api/v1/sources/1/scope"), "VIEW_ASSESSMENTS").content("{\"include\":[],\"exclude\":[]}"))
        .andExpect(status().isForbidden());
  }

  // ---- connection test -----------------------------------------------------------------------------------------

  @Test
  void connectionTestReportsVersionAuditsAndNeverEchoesTheSecret() throws Exception {
    HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    String version = Files.readString(Path.of("../../contracts/gitlab/version.json"));
    stub.createContext("/api/v4/version", ex -> {
      byte[] b = version.getBytes(StandardCharsets.UTF_8);
      ex.sendResponseHeaders("tok".equals(ex.getRequestHeaders().getFirst("PRIVATE-TOKEN")) ? 200 : 401, b.length);
      ex.getResponseBody().write(b);
      ex.close();
    });
    stub.start();
    try {
      String base = "http://127.0.0.1:" + stub.getAddress().getPort();
      long cred = newCredential(n("c"));
      String name = n("gl");
      long id = newSource(name, "GITLAB", base, cred);
      manage(put("/api/v1/credentials/" + cred + "/secret"), "{\"secret\":\"tok\"}").andExpect(status().isNoContent());
      manage(post("/api/v1/sources/" + id + "/test")).andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true))
          .andExpect(jsonPath("$.version").value("18.1.1-ee")).andExpect(jsonPath("$.edition").value("EE"))
          .andExpect(jsonPath("$.capabilities[0]").value("version")).andExpect(jsonPath("$.error").doesNotExist())
          .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("tok\""))));
      assertThat(audits("SOURCE_TESTED", name)).isEqualTo(1);

      manage(put("/api/v1/credentials/" + cred + "/secret"), "{\"secret\":\"wrong\"}").andExpect(status().isNoContent());
      manage(post("/api/v1/sources/" + id + "/test")).andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(false))
          .andExpect(jsonPath("$.error").value("AUTH")).andExpect(content().string(org.hamcrest.Matchers.not(
              org.hamcrest.Matchers.containsString("wrong"))));
      assertThat(jdbc.sql("SELECT reason FROM audit_event WHERE action = 'SOURCE_TESTED' AND outcome = 'FAILURE' AND target_id = ?")
          .param(name).query(String.class).single()).isEqualTo("AUTH");
    } finally {
      stub.stop(0);
    }
  }

  @Test
  void connectionTestWithoutCredentialIsACategorisedFailure() throws Exception {
    String name = n("sq");
    long id = newSource(name, "SONARQUBE", "http://127.0.0.1:1", null);
    manage(post("/api/v1/sources/" + id + "/test")).andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(false))
        .andExpect(jsonPath("$.error").value("NO_CREDENTIAL")).andExpect(jsonPath("$.capabilities").isEmpty());
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'SOURCE_TESTED' AND outcome = 'FAILURE' "
        + "AND reason = 'NO_CREDENTIAL' AND target_id = ?").param(name).query(Long.class).single()).isEqualTo(1);
  }

  @Test
  void openApiDescribesTheNewEndpoints() throws Exception {
    String spec = mvc.perform(as(get("/v3/api-docs"), "MANAGE_SOURCES")).andReturn().getResponse().getContentAsString();
    assertThat(spec).contains("/api/v1/credentials", "/api/v1/credentials/{id}/secret", "/api/v1/sources",
        "/api/v1/sources/{id}/test", "/api/v1/sources/{id}/scope");
  }
}
