package com.smg.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.smg.audit.AuditService;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.UserRequestPostProcessor;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** T05 security boundary: authentication, sessions, CSRF, lockout, RBAC, user admin, bootstrap, log hygiene. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SecurityTest {
  static final String PW = "Str0ng-Passw0rd!";
  static final String LOGIN = "/api/v1/auth/login";
  static final List<String> ALL_PERMISSIONS = List.of("VIEW_ASSESSMENTS", "RUN_ASSESSMENT", "CONTROL_JOBS",
      "MANAGE_SOURCES", "MANAGE_TAXONOMY", "MANAGE_METHODOLOGY", "APPROVE_METHODOLOGY", "APPROVE_OFFICIAL_RATING",
      "EXPORT_REPORTS", "MANAGE_USERS", "VIEW_AUDIT", "MANAGE_AI_CONFIG",
      "RATE_RESULTS");
  static final AtomicInteger SEQ = new AtomicInteger();

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired UserService users;
  @Autowired AuditService audit;
  @Autowired PasswordEncoder encoder;
  @Autowired FindByIndexNameSessionRepository<?> sessions;
  @Autowired BootstrapAdmin bootstrap;
  @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

  // ---- helpers -------------------------------------------------------------------------------------------------

  String newUser(String... roles) {
    String name = "user" + SEQ.incrementAndGet() + "-" + System.nanoTime() % 100000;
    users.create(name, "Name " + name, PW, List.of(roles), "admin");
    return name;
  }

  long id(String username) {
    return jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(username).query(Long.class).single();
  }

  /**
   * SPA double-submit: the XSRF-TOKEN cookie echoed in the header. Spring's csrf() post-processor is not used: it swaps
   * the shared filter's repository for a session-backed one and masks the header, which the SPA handler rejects.
   */
  static RequestPostProcessor xsrf() {
    return req -> {
      Cookie[] old = req.getCookies() == null ? new Cookie[0] : req.getCookies();
      Cookie[] all = java.util.Arrays.copyOf(old, old.length + 1);
      all[old.length] = new Cookie("XSRF-TOKEN", "test-xsrf");
      req.setCookies(all);
      req.addHeader("X-XSRF-TOKEN", "test-xsrf");
      return req;
    };
  }

  static UserRequestPostProcessor admin() {
    return user("admin").authorities(() -> "MANAGE_USERS");
  }

  static MockHttpServletRequestBuilder loginRequest(String username, String password) {
    return post(LOGIN).contentType(MediaType.APPLICATION_JSON)
        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}");
  }

  MvcResult login(String username, String password) throws Exception {
    return mvc.perform(loginRequest(username, password).with(xsrf())).andReturn();
  }

  String session(String username) throws Exception {
    MvcResult r = login(username, PW);
    assertThat(r.getResponse().getStatus()).isEqualTo(200);
    return cookie(r, "SESSION");
  }

  static String setCookie(MvcResult r, String name) {
    return r.getResponse().getHeaders("Set-Cookie").stream().filter(h -> h.startsWith(name + "="))
        .reduce((a, b) -> b).orElse(null);
  }

  static String cookie(MvcResult r, String name) {
    String h = setCookie(r, name);
    return h.substring(name.length() + 1, h.indexOf(';'));
  }

  int me(String sid) throws Exception {
    return mvc.perform(get("/api/v1/auth/me").cookie(new Cookie("SESSION", sid))).andReturn().getResponse().getStatus();
  }

  long auditCount(String action, String actor, String reason) {
    return jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = ? AND actor_name = ? AND reason = ?")
        .params(action, actor, reason).query(Long.class).single();
  }

  long auditCount(String action, String target) {
    return jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = ? AND target_id = ?")
        .params(action, target).query(Long.class).single();
  }

  record Account(String status, int failedLoginCount) {}

  Account account(String username) {
    return jdbc.sql("SELECT status, failed_login_count FROM app_user WHERE username = ?").param(username)
        .query(Account.class).single();
  }

  // ---- authentication and sessions ---------------------------------------------------------------------------

  @Test
  void strictContentSecurityPolicyOnApiAndSpaResponses() throws Exception {
    String csp = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; "
        + "font-src 'self'; object-src 'none'; base-uri 'self'; frame-ancestors 'none'; form-action 'self'";
    for (String path : new String[] {"/api/v1/users", "/actuator/health", "/", "/login", "/index.html"}) {
      mvc.perform(get(path)).andExpect(header().string("Content-Security-Policy", csp));
    }
  }

  @Test
  void unauthenticatedIs401ProblemAndCreatesNoSession() throws Exception {
    for (String path : List.of("/api/v1/auth/me", "/api/v1/users", "/api/v1/audit", "/api/v1/system/info", "/v3/api-docs")) {
      MvcResult r = mvc.perform(get(path))
          .andExpect(status().isUnauthorized())
          .andExpect(content().contentType("application/problem+json"))
          .andExpect(jsonPath("$.status").value(401))
          .andExpect(jsonPath("$.title").value("Unauthorized"))
          .andExpect(jsonPath("$.detail").value("Authentication required"))
          .andReturn();
      assertThat(setCookie(r, "SESSION")).isNull();
    }
    mvc.perform(get("/actuator/health")).andExpect(status().isOk());
  }

  @Test
  void loginCreatesHardenedServerSessionAndAudits() throws Exception {
    String name = newUser("MANAGEMENT_VIEWER", "SECURITY_ADMIN");
    MvcResult r = mvc.perform(loginRequest(name.toUpperCase(), PW).with(xsrf()).header("X-Request-Id", "corr-" + name))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.username").value(name))
        .andExpect(jsonPath("$.displayName").value("Name " + name))
        .andExpect(jsonPath("$.permissions").value(org.hamcrest.Matchers.contains("MANAGE_USERS", "VIEW_ASSESSMENTS", "VIEW_AUDIT")))
        .andReturn();
    assertThat(setCookie(r, "SESSION")).contains("Secure", "HttpOnly", "SameSite=Strict");
    String sid = cookie(r, "SESSION");
    assertThat(me(sid)).isEqualTo(200);
    mvc.perform(get("/api/v1/auth/me").cookie(new Cookie("SESSION", sid))).andExpect(jsonPath("$.username").value(name));
    // Server-side row with the configured timeout (test profile: 15m).
    assertThat(jdbc.sql("SELECT MAX_INACTIVE_INTERVAL FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?").param(name)
        .query(Integer.class).single()).isEqualTo(900);
    Map<String, Object> row = jdbc.sql("SELECT actor_user_id, correlation_id, client_address, outcome, category FROM audit_event "
        + "WHERE action = 'LOGIN' AND actor_name = ?").param(name).query().singleRow();
    assertThat(row.get("CORRELATION_ID")).isEqualTo("corr-" + name);
    assertThat(row.get("CLIENT_ADDRESS")).isEqualTo("127.0.0.1");
    assertThat(row.get("OUTCOME")).isEqualTo("SUCCESS");
    assertThat(row.get("CATEGORY")).isEqualTo("SECURITY");
    assertThat(((Number) row.get("ACTOR_USER_ID")).longValue()).isEqualTo(id(name));
  }

  @Test
  void logoutEndsSessionAndAudits() throws Exception {
    String name = newUser();
    String sid = session(name);
    mvc.perform(post("/api/v1/auth/logout").with(xsrf()).cookie(new Cookie("SESSION", sid)))
        .andExpect(status().isNoContent());
    assertThat(me(sid)).isEqualTo(401);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?").param(name).query(Long.class).single()).isZero();
    assertThat(auditCount("LOGOUT", name)).isEqualTo(1);
  }

  @Test
  void sessionIdRotatesOnLogin() throws Exception {
    String a = newUser();
    String b = newUser();
    String sidA = session(a);
    MvcResult r = mvc.perform(loginRequest(b, PW).with(xsrf()).cookie(new Cookie("SESSION", sidA))).andReturn();
    String sidB = cookie(r, "SESSION");
    assertThat(sidB).isNotEqualTo(sidA);
    assertThat(me(sidA)).isEqualTo(401);
    mvc.perform(get("/api/v1/auth/me").cookie(new Cookie("SESSION", sidB))).andExpect(jsonPath("$.username").value(b));
  }

  @Test
  void noUsernameEnumeration() throws Exception {
    String wrong = newUser();
    String locked = newUser();
    String disabled = newUser();
    jdbc.sql("UPDATE app_user SET status = 'LOCKED' WHERE username = ?").param(locked).update();
    jdbc.sql("UPDATE app_user SET status = 'DISABLED' WHERE username = ?").param(disabled).update();
    String unknown = "nobody-" + System.nanoTime();
    List<String> bodies = new ArrayList<>();
    for (String[] attempt : new String[][] {{unknown, PW}, {wrong, "Wr0ng-Passw0rd!"}, {locked, PW}, {disabled, PW}}) {
      MvcResult r = mvc.perform(loginRequest(attempt[0], attempt[1]).with(xsrf()))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.detail").value("Authentication failed"))
          .andReturn();
      bodies.add(r.getResponse().getContentAsString());
      assertThat(setCookie(r, "SESSION")).isNull();
    }
    assertThat(Set.copyOf(bodies)).hasSize(1);
    assertThat(auditCount("LOGIN", unknown, "bad credentials")).isEqualTo(1);
    assertThat(auditCount("LOGIN", wrong, "bad credentials")).isEqualTo(1);
    assertThat(auditCount("LOGIN", locked, "LockedException")).isEqualTo(1);
    assertThat(auditCount("LOGIN", disabled, "DisabledException")).isEqualTo(1);
  }

  @Test
  void lockoutAfterMaxFailuresAndAdminUnlock() throws Exception {
    String name = newUser();
    login(name, "Wr0ng-Passw0rd!");
    assertThat(account(name)).isEqualTo(new Account("ACTIVE", 1));
    assertThat(auditCount("ACCOUNT_LOCKED", name)).isZero();
    session(name); // success resets the counter
    assertThat(account(name).failedLoginCount()).isZero();
    for (int i = 0; i < 3; i++) {
      login(name, "Wr0ng-Passw0rd!");
    }
    assertThat(account(name)).isEqualTo(new Account("LOCKED", 3));
    assertThat(auditCount("ACCOUNT_LOCKED", name, "too many failed logins")).isEqualTo(1);
    login(name, "Wr0ng-Passw0rd!"); // password checked first, still generic, not counted again
    assertThat(account(name).failedLoginCount()).isEqualTo(3);
    assertThat(auditCount("ACCOUNT_LOCKED", name)).isEqualTo(1);
    assertThat(auditCount("LOGIN", name, "bad credentials")).isEqualTo(5);
    assertThat(login(name, PW).getResponse().getStatus()).isEqualTo(401);
    assertThat(auditCount("LOGIN", name, "LockedException")).isEqualTo(1);

    long statusAuditsBefore = auditCount("USER_STATUS_CHANGED", "admin", "ACTIVE");
    mvc.perform(put("/api/v1/users/" + id(name) + "/status").with(admin()).with(xsrf())
        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"ACTIVE\"}")).andExpect(status().isNoContent());
    assertThat(account(name)).isEqualTo(new Account("ACTIVE", 0));
    assertThat(auditCount("USER_STATUS_CHANGED", "admin", "ACTIVE")).isEqualTo(statusAuditsBefore + 1);
    session(name);
  }

  // ---- CSRF --------------------------------------------------------------------------------------------------

  @Test
  void csrfRejectedWithoutTokenAndAudited() throws Exception {
    String name = newUser();
    mvc.perform(loginRequest(name, PW))
        .andExpect(status().isForbidden())
        .andExpect(content().contentType("application/problem+json"))
        .andExpect(jsonPath("$.status").value(403))
        .andExpect(jsonPath("$.title").value("Forbidden"))
        .andExpect(jsonPath("$.detail").value("Access denied"));
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'ACCESS_DENIED' AND actor_name IS NULL "
        + "AND reason = 'csrf' AND target_id = 'POST /api/v1/auth/login' AND outcome = 'DENIED'").query(Long.class).single()).isPositive();
    assertThat(auditCount("LOGIN", name)).isZero();

    String sid = session(name);
    mvc.perform(post("/api/v1/auth/logout").cookie(new Cookie("SESSION", sid))).andExpect(status().isForbidden());
    assertThat(auditCount("ACCESS_DENIED", name, "csrf")).isEqualTo(1);
    assertThat(me(sid)).isEqualTo(200);
  }

  @Test
  void spaCsrfCookieFlowWithRotationOnLogin() throws Exception {
    String name = newUser();
    MvcResult first = mvc.perform(get("/api/v1/auth/me")).andExpect(status().isUnauthorized()).andReturn();
    Cookie xsrf = first.getResponse().getCookie("XSRF-TOKEN");
    assertThat(xsrf.getSecure()).isTrue();
    assertThat(xsrf.isHttpOnly()).isFalse(); // the SPA reads it
    assertThat(xsrf.getAttribute("SameSite")).isEqualTo("Strict");
    String t1 = cookie(first, "XSRF-TOKEN");
    MvcResult in = mvc.perform(loginRequest(name, PW).cookie(new Cookie("XSRF-TOKEN", t1)).header("X-XSRF-TOKEN", t1))
        .andExpect(status().isOk()).andReturn();
    String t2 = cookie(in, "XSRF-TOKEN");
    assertThat(t2).isNotEmpty().isNotEqualTo(t1);
    String sid = cookie(in, "SESSION");
    mvc.perform(post("/api/v1/auth/logout").cookie(new Cookie("SESSION", sid), new Cookie("XSRF-TOKEN", t2))
        .header("X-XSRF-TOKEN", t1)).andExpect(status().isForbidden());
    mvc.perform(post("/api/v1/auth/logout").cookie(new Cookie("SESSION", sid), new Cookie("XSRF-TOKEN", t2))
        .header("X-XSRF-TOKEN", t2)).andExpect(status().isNoContent());
  }

  // ---- RBAC --------------------------------------------------------------------------------------------------

  @Test
  void permissionCatalogAndPersonaRoles() {
    assertThat(jdbc.sql("SELECT code FROM app_permission ORDER BY code").query(String.class).list())
        .containsExactlyInAnyOrderElementsOf(ALL_PERMISSIONS);
    Map<String, List<String>> roles = new TreeMap<>();
    jdbc.sql("SELECT r.code AS role, p.code AS perm FROM app_role r JOIN app_role_permission rp ON rp.role_id = r.id "
        + "JOIN app_permission p ON p.id = rp.permission_id ORDER BY r.code, p.code").query()
        .listOfRows().forEach(m -> roles.computeIfAbsent((String) m.get("ROLE"), k -> new ArrayList<>()).add((String) m.get("PERM")));
    assertThat(roles).isEqualTo(Map.of(
        "ASSESSMENT_OPERATOR", List.of("CONTROL_JOBS", "RUN_ASSESSMENT"),
        "INTEGRATION_ADMIN", List.of("MANAGE_AI_CONFIG", "MANAGE_SOURCES"),
        "MANAGEMENT_VIEWER", List.of("VIEW_ASSESSMENTS"),
        "METHODOLOGY_ADMIN", List.of("MANAGE_METHODOLOGY", "MANAGE_TAXONOMY"),
        "OFFICIAL_RATING_APPROVER", List.of("APPROVE_OFFICIAL_RATING", "RATE_RESULTS"),
        "REPORT_EXPORTER", List.of("EXPORT_REPORTS"),
        "SECURITY_ADMIN", List.of("MANAGE_USERS", "VIEW_AUDIT"),
        "SME_REVIEWER", List.of("APPROVE_METHODOLOGY", "MANAGE_TAXONOMY", "RATE_RESULTS")));
  }

  @Test
  void missingPermissionIs403AndAudited() throws Exception {
    String viewer = newUser("MANAGEMENT_VIEWER");
    String sid = session(viewer);
    mvc.perform(get("/api/v1/users").cookie(new Cookie("SESSION", sid)))
        .andExpect(status().isForbidden())
        .andExpect(content().contentType("application/problem+json"))
        .andExpect(jsonPath("$.detail").value("Access denied"));
    mvc.perform(get("/api/v1/audit").cookie(new Cookie("SESSION", sid))).andExpect(status().isForbidden());
    Map<String, Object> row = jdbc.sql("SELECT outcome, category, target_type, actor_user_id FROM audit_event "
        + "WHERE action = 'ACCESS_DENIED' AND actor_name = ? AND reason = 'permission' AND target_id = 'GET /api/v1/users'")
        .param(viewer).query().singleRow();
    assertThat(row).containsEntry("OUTCOME", "DENIED").containsEntry("CATEGORY", "SECURITY").containsEntry("TARGET_TYPE", "HTTP");
    assertThat(((Number) row.get("ACTOR_USER_ID")).longValue()).isEqualTo(id(viewer));
    assertThat(auditCount("ACCESS_DENIED", viewer, "permission")).isEqualTo(2);
  }

  @Test
  void eachPermissionGuardsItsEndpoints() throws Exception {
    record Endpoint(java.util.function.Supplier<MockHttpServletRequestBuilder> request, String permission) {}
    String create = "{\"username\":\"perm-%d\",\"displayName\":\"P\",\"password\":\"" + PW + "\",\"roles\":[\"NO_SUCH_ROLE\"]}";
    List<Endpoint> endpoints = List.of(
        new Endpoint(() -> get("/api/v1/users"), "MANAGE_USERS"),
        new Endpoint(() -> get("/api/v1/users/roles"), "MANAGE_USERS"),
        new Endpoint(() -> get("/api/v1/users/sessions"), "MANAGE_USERS"),
        new Endpoint(() -> delete("/api/v1/users/sessions/none"), "MANAGE_USERS"),
        new Endpoint(() -> post("/api/v1/users").contentType(MediaType.APPLICATION_JSON).content(create.formatted(System.nanoTime())),
            "MANAGE_USERS"),
        new Endpoint(() -> put("/api/v1/users/0/status").contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"ACTIVE\"}"),
            "MANAGE_USERS"),
        new Endpoint(() -> put("/api/v1/users/0/roles/MANAGEMENT_VIEWER"), "MANAGE_USERS"),
        new Endpoint(() -> delete("/api/v1/users/0/roles/MANAGEMENT_VIEWER"), "MANAGE_USERS"),
        new Endpoint(() -> get("/api/v1/audit"), "VIEW_AUDIT"));
    for (Endpoint e : endpoints) {
      String[] others = ALL_PERMISSIONS.stream().filter(p -> !p.equals(e.permission())).toArray(String[]::new);
      mvc.perform(e.request().get().with(user("x").authorities(authorities(others))).with(xsrf()))
          .andExpect(status().isForbidden());
      int allowed = mvc.perform(e.request().get().with(user("x").authorities(authorities(e.permission()))).with(xsrf()))
          .andReturn().getResponse().getStatus();
      assertThat(allowed).as(e.permission()).isIn(200, 404);
    }
  }

  static List<org.springframework.security.core.GrantedAuthority> authorities(String... codes) {
    return java.util.Arrays.stream(codes)
        .map(c -> (org.springframework.security.core.GrantedAuthority) () -> c).toList();
  }

  /** Deny by default for authorisation too: every /api handler needs @PreAuthorize unless listed here. */
  @Test
  void everyApiEndpointDeclaresAPermission() {
    Set<String> anyAuthenticated = Set.of("/api/v1/auth/login", "/api/v1/auth/logout", "/api/v1/auth/me", "/api/v1/system/info",
        "/api/v1/webhooks/gitlab/{endpointId}"); // webhook: authenticated by its per-endpoint secret (T09)
    List<String> unguarded = new ArrayList<>();
    mappings.getHandlerMethods().forEach((info, method) -> {
      Set<String> paths = info.getPatternValues();
      boolean api = paths.stream().anyMatch(p -> p.startsWith("/api/"));
      boolean guarded = method.hasMethodAnnotation(PreAuthorize.class)
          || AnnotatedElementUtils.hasAnnotation(method.getBeanType(), PreAuthorize.class);
      if (api && !guarded && !anyAuthenticated.containsAll(paths)) {
        unguarded.add(paths.toString());
      }
    });
    assertThat(unguarded).isEmpty();
  }

  // ---- user administration -----------------------------------------------------------------------------------

  @Test
  void rolesListsTheGrantableRoleCodes() throws Exception {
    mvc.perform(get("/api/v1/users/roles").with(admin())).andExpect(status().isOk())
        .andExpect(jsonPath("$[0]").value("ASSESSMENT_OPERATOR"))
        .andExpect(jsonPath("$[?(@ == 'SECURITY_ADMIN')]").isNotEmpty());
  }

  @Test
  void createListGrantRevokeAreAudited() throws Exception {
    String name = "created-" + System.nanoTime();
    String location = mvc.perform(post("/api/v1/users").with(admin()).with(xsrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"username\":\"" + name.toUpperCase() + "\",\"displayName\":\"C\",\"password\":\"" + PW
                + "\",\"roles\":[\"REPORT_EXPORTER\",\"MANAGEMENT_VIEWER\"]}"))
        .andExpect(status().isCreated()).andReturn().getResponse().getHeader("Location");
    long id = id(name);
    assertThat(location).isEqualTo("/api/v1/users/" + id);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'USER_CREATED' AND target_id = ? AND actor_name = 'admin'")
        .param(name).query(Long.class).single()).isEqualTo(1);
    assertThat(auditCount("ROLE_GRANTED", name)).isEqualTo(2);
    assertThat(jdbc.sql("SELECT granted_by FROM app_user_role WHERE user_id = ? AND ROWNUM = 1").param(id).query(Long.class).single())
        .isEqualTo(id("admin"));
    String bare = newUser();
    mvc.perform(get("/api/v1/users").with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[?(@.username == '" + name + "')].roles[*]").value(org.hamcrest.Matchers.contains("MANAGEMENT_VIEWER", "REPORT_EXPORTER")))
        .andExpect(jsonPath("$[?(@.username == '" + name + "')].displayName").value("C"))
        .andExpect(jsonPath("$[?(@.username == '" + name + "')].status").value("ACTIVE"))
        .andExpect(jsonPath("$[?(@.username == '" + name + "')].id").value((int) id))
        .andExpect(jsonPath("$[?(@.username == '" + bare + "')].roles[*]").isEmpty());

    mvc.perform(put("/api/v1/users/" + id + "/roles/SME_REVIEWER").with(admin()).with(xsrf())).andExpect(status().isNoContent());
    mvc.perform(put("/api/v1/users/" + id + "/roles/SME_REVIEWER").with(admin()).with(xsrf())).andExpect(status().isNoContent());
    assertThat(auditCount("ROLE_GRANTED", "admin", "SME_REVIEWER")).isPositive();
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'ROLE_GRANTED' AND target_id = ? AND reason = 'SME_REVIEWER'")
        .param(name).query(Long.class).single()).isEqualTo(1);
    mvc.perform(delete("/api/v1/users/" + id + "/roles/SME_REVIEWER").with(admin()).with(xsrf())).andExpect(status().isNoContent());
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'ROLE_REVOKED' AND target_id = ? AND reason = 'SME_REVIEWER' "
        + "AND actor_name = 'admin'").param(name).query(Long.class).single()).isEqualTo(1);
    mvc.perform(delete("/api/v1/users/" + id + "/roles/SME_REVIEWER").with(admin()).with(xsrf()))
        .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail").value("Role not granted"));
  }

  @Test
  void userAdminRejectsBadInput() throws Exception {
    String taken = newUser();
    String body = "{\"username\":\"%s\",\"displayName\":\"D\",\"password\":\"%s\",\"roles\":[%s]}";
    mvc.perform(createRequest(body.formatted(taken, PW, ""))).andExpect(status().isConflict())
        .andExpect(jsonPath("$.detail").value("Username already exists"));
    mvc.perform(createRequest(body.formatted("weak-" + System.nanoTime(), "weakpassword", ""))).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.startsWith("Password must be")));
    mvc.perform(createRequest(body.formatted("bad name", PW, ""))).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.startsWith("Username must be")));
    mvc.perform(createRequest("{\"username\":\"x\"}")).andExpect(status().isBadRequest());
    String rolledBack = "rollback-" + System.nanoTime();
    mvc.perform(createRequest(body.formatted(rolledBack, PW, "\"NO_SUCH_ROLE\""))).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.detail").value("Unknown role"));
    assertThat(jdbc.sql("SELECT COUNT(*) FROM app_user WHERE username = ?").param(rolledBack).query(Long.class).single()).isZero();

    long id = id(taken);
    mvc.perform(put("/api/v1/users/" + id + "/status").with(admin()).with(xsrf()).contentType(MediaType.APPLICATION_JSON)
        .content("{\"status\":\"LOCKED\"}")).andExpect(status().isBadRequest());
    mvc.perform(put("/api/v1/users/0/status").with(admin()).with(xsrf()).contentType(MediaType.APPLICATION_JSON)
        .content("{\"status\":\"DISABLED\"}")).andExpect(status().isNotFound()).andExpect(jsonPath("$.detail").value("Unknown user"));
    mvc.perform(put("/api/v1/users/0/roles/SME_REVIEWER").with(admin()).with(xsrf())).andExpect(status().isNotFound());
    mvc.perform(put("/api/v1/users/" + id + "/roles/NO_SUCH_ROLE").with(admin()).with(xsrf())).andExpect(status().isNotFound());
  }

  MockHttpServletRequestBuilder createRequest(String json) {
    return post("/api/v1/users").with(admin()).with(xsrf()).contentType(MediaType.APPLICATION_JSON).content(json);
  }

  @Test
  void accountChangesEndTheUsersSessions() throws Exception {
    String name = newUser("MANAGEMENT_VIEWER");
    long id = id(name);
    String sid = session(name);
    mvc.perform(put("/api/v1/users/" + id + "/roles/REPORT_EXPORTER").with(admin()).with(xsrf())).andExpect(status().isNoContent());
    assertThat(me(sid)).isEqualTo(401);
    sid = session(name);
    mvc.perform(delete("/api/v1/users/" + id + "/roles/REPORT_EXPORTER").with(admin()).with(xsrf())).andExpect(status().isNoContent());
    assertThat(me(sid)).isEqualTo(401);
    sid = session(name);
    mvc.perform(put("/api/v1/users/" + id + "/status").with(admin()).with(xsrf()).contentType(MediaType.APPLICATION_JSON)
        .content("{\"status\":\"DISABLED\"}")).andExpect(status().isNoContent());
    assertThat(me(sid)).isEqualTo(401);
    assertThat(account(name).status()).isEqualTo("DISABLED");
    assertThat(login(name, PW).getResponse().getStatus()).isEqualTo(401);
  }

  @Test
  void lastActiveUserAdministratorCannotBeRemoved() throws Exception { // acted on by another principal: no self-change
    long admin = id("admin");
    // Only the bootstrap admin may hold MANAGE_USERS for this test; other test-created holders are disabled.
    jdbc.sql("UPDATE app_user SET status = 'DISABLED' WHERE username <> 'admin' AND id IN (SELECT ur.user_id FROM app_user_role ur "
        + "JOIN app_role r ON r.id = ur.role_id WHERE r.code = 'SECURITY_ADMIN')").update();
    mvc.perform(put("/api/v1/users/" + admin + "/status").with(otherAdmin()).with(xsrf()).contentType(MediaType.APPLICATION_JSON)
        .content("{\"status\":\"DISABLED\"}")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.detail").value("The last active user administrator cannot be removed"));
    mvc.perform(delete("/api/v1/users/" + admin + "/roles/SECURITY_ADMIN").with(otherAdmin()).with(xsrf()))
        .andExpect(status().isConflict());
    assertThat(account("admin").status()).isEqualTo("ACTIVE");
    assertThat(users.list().stream().filter(u -> u.username().equals("admin")).findFirst().orElseThrow().roles()).contains("SECURITY_ADMIN");

    String second = newUser("SECURITY_ADMIN");
    jdbc.sql("UPDATE app_user SET status = 'LOCKED' WHERE username = ?").param(second).update();
    mvc.perform(delete("/api/v1/users/" + admin + "/roles/SECURITY_ADMIN").with(otherAdmin()).with(xsrf()))
        .andExpect(status().isConflict()); // a locked holder does not count
    jdbc.sql("UPDATE app_user SET status = 'ACTIVE' WHERE username = ?").param(second).update();
    mvc.perform(delete("/api/v1/users/" + admin + "/roles/SECURITY_ADMIN").with(otherAdmin()).with(xsrf()))
        .andExpect(status().isNoContent());
    mvc.perform(put("/api/v1/users/" + admin + "/roles/SECURITY_ADMIN").with(user(second).authorities(() -> "MANAGE_USERS"))
        .with(xsrf())).andExpect(status().isNoContent());
  }

  static UserRequestPostProcessor otherAdmin() {
    return user("other-admin").authorities(() -> "MANAGE_USERS");
  }

  /** R1 Sev3 #2: changes to your own status or roles are refused (403) and audited; nothing changes. */
  @Test
  void nobodyChangesTheirOwnRolesOrStatus() throws Exception {
    String self = newUser("SECURITY_ADMIN");
    long id = id(self);
    UserRequestPostProcessor me = user(self).authorities(() -> "MANAGE_USERS");
    List<MockHttpServletRequestBuilder> changes = List.of(
        put("/api/v1/users/" + id + "/status").contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"DISABLED\"}"),
        post("/api/v1/users/" + id + "/unlock"),
        put("/api/v1/users/" + id + "/roles/INTEGRATION_ADMIN"),
        delete("/api/v1/users/" + id + "/roles/SECURITY_ADMIN"));
    for (MockHttpServletRequestBuilder change : changes) {
      mvc.perform(change.with(me).with(xsrf())).andExpect(status().isForbidden())
          .andExpect(jsonPath("$.detail").value("You cannot change your own roles or status"));
    }
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'SELF_CHANGE_DENIED' AND actor_name = ? "
        + "AND target_id = ? AND outcome = 'DENIED' AND reason = 'own roles or status'").params(self, self)
        .query(Long.class).single()).isEqualTo(4);
    assertThat(account(self).status()).isEqualTo("ACTIVE");
    assertThat(users.list().stream().filter(u -> u.username().equals(self)).findFirst().orElseThrow().roles())
        .containsExactly("SECURITY_ADMIN");
    mvc.perform(put("/api/v1/users/0/status").with(me).with(xsrf()).contentType(MediaType.APPLICATION_JSON)
        .content("{\"status\":\"ACTIVE\"}")).andExpect(status().isNotFound());
  }

  /** R1 Sev4 #4: parallel bad passwords lock the account once, count to the limit and audit ACCOUNT_LOCKED once. */
  @Test
  void parallelFailuresLockExactlyOnce() throws Exception {
    String name = newUser();
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
    try {
      java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
      List<java.util.concurrent.Future<?>> done = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        done.add(pool.submit(() -> {
          go.await();
          users.loginFailed(name);
          return null;
        }));
      }
      go.countDown();
      for (java.util.concurrent.Future<?> f : done) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    assertThat(account(name)).isEqualTo(new Account("LOCKED", 3));
    assertThat(auditCount("ACCOUNT_LOCKED", name)).isEqualTo(1);
    assertThat(jdbc.sql("SELECT locked_until FROM app_user WHERE username = ?").param(name).query(Object.class).single()).isNotNull();
  }

  // ---- bootstrap, password policy, log hygiene ---------------------------------------------------------------

  @Test
  void bootstrapAdminCreatedOnceOnly() {
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'BOOTSTRAP_ADMIN' AND target_id = 'admin' "
        + "AND client_address IS NULL AND correlation_id IS NULL").query(Long.class).single()).isEqualTo(1);
    long before = users.count();
    bootstrap.run(null);
    assertThat(users.count()).isEqualTo(before);
    assertThat(auditCount("BOOTSTRAP_ADMIN", "admin")).isEqualTo(1);
    assertThat(users.list().stream().filter(u -> u.username().equals("admin")).findFirst().orElseThrow().roles())
        .contains(BootstrapAdmin.ROLE);
  }

  @Test
  void passwordPolicy() {
    assertThat(UserService.acceptablePassword("Abcdefghij1!", "bob")).isTrue();     // 12 chars, 4 classes
    assertThat(UserService.acceptablePassword("Abcdefghi1!", "bob")).isFalse();     // 11 chars
    assertThat(UserService.acceptablePassword("abcdefghij1!", "bob")).isTrue();     // exactly 3 classes
    assertThat(UserService.acceptablePassword("abcdefghijk1", "bob")).isFalse();    // 2 classes
    assertThat(UserService.acceptablePassword("abcdefghijkl", "bob")).isFalse();    // 1 class
    assertThat(UserService.acceptablePassword("Aa1" + "x".repeat(69), "bob")).isTrue();   // 72 bytes
    assertThat(UserService.acceptablePassword("Aa1" + "x".repeat(70), "bob")).isFalse();  // 73 bytes
    assertThat(UserService.acceptablePassword("Aa1" + "é".repeat(35), "bob")).isFalse();  // 38 chars, 73 bytes
    assertThat(UserService.acceptablePassword("xBOB-Passw0rd!", "bob")).isFalse();  // contains username
  }

  @Test
  void requestRecordsMaskPasswordsInToString() {
    assertThat(new AuthController.LoginRequest("alice", "Secret-Pw-123").toString())
        .isEqualTo("LoginRequest[username=alice, password=[PROTECTED]]");
    assertThat(new UserAdminController.CreateUser("bob", "Bob", "Secret-Pw-123", List.of("R")).toString())
        .isEqualTo("CreateUser[username=bob, roles=[R], password=[PROTECTED]]");
  }

  @Test
  void passwordsNeverReachTheLogs() throws Exception {
    Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    Level level = root.getLevel();
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    root.addAppender(appender);
    root.setLevel(Level.DEBUG);
    List<String> secrets = List.of("Wr0ng-Secret-Pw!", "Cre8te-Secret-Pw!", "weaksecretpw", "B00t-Secret-Pw!", PW);
    try {
      String name = newUser();
      login(name, secrets.get(0));
      login(name, PW);
      mvc.perform(createRequest("{\"username\":\"logged-" + System.nanoTime() + "\",\"displayName\":\"L\",\"password\":\""
          + secrets.get(1) + "\",\"roles\":[]}")).andExpect(status().isCreated());
      mvc.perform(createRequest("{\"username\":\"weak-" + System.nanoTime() + "\",\"displayName\":\"L\",\"password\":\""
          + secrets.get(2) + "\",\"roles\":[]}")).andExpect(status().isBadRequest());
      UserService fresh = spy(new UserService(jdbc, encoder, audit, sessions, 3, java.time.Duration.ofMinutes(15), java.time.Clock.systemUTC()));
      doReturn(0L).when(fresh).count();
      new BootstrapAdmin(fresh, audit, "bootlog-" + System.nanoTime(), secrets.get(3), true).run(null);
    } finally {
      root.detachAppender(appender);
      root.setLevel(level);
    }
    List<String> lines = appender.list.stream().map(e -> e.getFormattedMessage()
        + (e.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(e.getThrowableProxy()))).toList();
    assertThat(lines).anyMatch(l -> l.contains("password=[PROTECTED]")).anyMatch(l -> l.contains("Bootstrap administrator created"));
    for (String secret : secrets) {
      assertThat(lines).noneMatch(l -> l.contains(secret));
    }
  }
}
