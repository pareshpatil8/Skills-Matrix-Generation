package com.smg.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** UI-16: the administrator lists live sessions and ends one (audited); no session id is ever returned. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SessionAdminTest {
  static final AtomicInteger SEQ = new AtomicInteger();

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired UserService users;

  static RequestPostProcessor xsrf() {
    return req -> {
      req.setCookies(new Cookie("XSRF-TOKEN", "t"));
      req.addHeader("X-XSRF-TOKEN", "t");
      return req;
    };
  }

  /** Signs a new user in; returns the cookie value. */
  String signIn(String name) throws Exception {
    users.create(name, "N", SecurityTest.PW, List.of("MANAGEMENT_VIEWER"), "admin");
    MvcResult r = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
        .content("{\"username\":\"" + name + "\",\"password\":\"" + SecurityTest.PW + "\"}").with(xsrf())).andReturn();
    return SecurityTest.cookie(r, "SESSION");
  }

  RequestPostProcessor admin() {
    return user("sess-admin").authorities(() -> "MANAGE_USERS");
  }

  @Test
  void listsLiveSessionsWithoutTheSessionIdAndRevokesOneWithAnAuditRow() throws Exception {
    String name = "sess" + SEQ.incrementAndGet() + "-" + System.nanoTime() % 100000;
    String cookie = signIn(name);
    String primary = jdbc.sql("SELECT PRIMARY_ID FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?").param(name)
        .query(String.class).single();
    String body = mvc.perform(get("/api/v1/users/sessions").with(admin())).andExpect(status().isOk())
        .andExpect(jsonPath("$[?(@.username == '" + name + "')].id").value(primary))
        .andExpect(jsonPath("$[?(@.username == '" + name + "')].createdAt").isNotEmpty())
        .andExpect(jsonPath("$[?(@.username == '" + name + "')].lastAccessAt").isNotEmpty())
        .andExpect(jsonPath("$[?(@.username == '" + name + "')].expiresAt").isNotEmpty())
        .andReturn().getResponse().getContentAsString();
    assertThat(body).doesNotContain(cookie).doesNotContain("sessionId");

    mvc.perform(delete("/api/v1/users/sessions/" + primary).with(admin()).with(xsrf()))
        .andExpect(status().isNoContent());
    assertThat(mvc.perform(get("/api/v1/auth/me").cookie(new Cookie("SESSION", cookie))).andReturn().getResponse()
        .getStatus()).isEqualTo(401);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'SESSION_REVOKED' AND actor_name = "
        + "'sess-admin' AND target_id = ? AND outcome = 'SUCCESS'").param(name).query(Long.class).single()).isOne();
    mvc.perform(get("/api/v1/users/sessions").with(admin()))
        .andExpect(jsonPath("$[?(@.username == '" + name + "')]").isEmpty());
    mvc.perform(delete("/api/v1/users/sessions/" + primary).with(admin()).with(xsrf()))
        .andExpect(status().isNotFound());
  }

  @Test
  void expiredAndAnonymousSessionsAreNotListed() throws Exception {
    String name = "sess" + SEQ.incrementAndGet() + "-" + System.nanoTime() % 100000;
    signIn(name);
    jdbc.sql("UPDATE SPRING_SESSION SET EXPIRY_TIME = 1 WHERE PRINCIPAL_NAME = ?").param(name).update();
    jdbc.sql("INSERT INTO SPRING_SESSION (PRIMARY_ID, SESSION_ID, CREATION_TIME, LAST_ACCESS_TIME, "
        + "MAX_INACTIVE_INTERVAL, EXPIRY_TIME) VALUES ('11111111-1111-1111-1111-111111111111', "
        + "'22222222-2222-2222-2222-222222222222', 1, 1, 900, 99999999999999)").update();
    try {
      mvc.perform(get("/api/v1/users/sessions").with(admin())).andExpect(status().isOk())
          .andExpect(jsonPath("$[?(@.username == '" + name + "')]").isEmpty())
          .andExpect(jsonPath("$[?(@.id == '11111111-1111-1111-1111-111111111111')]").isEmpty());
      mvc.perform(delete("/api/v1/users/sessions/11111111-1111-1111-1111-111111111111").with(admin()).with(xsrf()))
          .andExpect(status().isNotFound());
    } finally {
      jdbc.sql("DELETE FROM SPRING_SESSION WHERE PRIMARY_ID = '11111111-1111-1111-1111-111111111111'").update();
    }
  }

  @Test
  void timesAreReturnedAsUtcInstants() throws Exception {
    jdbc.sql("INSERT INTO SPRING_SESSION (PRIMARY_ID, SESSION_ID, CREATION_TIME, LAST_ACCESS_TIME, "
        + "MAX_INACTIVE_INTERVAL, EXPIRY_TIME, PRINCIPAL_NAME) VALUES ('33333333-3333-3333-3333-333333333333', "
        + "'44444444-4444-4444-4444-444444444444', 1000000000000, 1000000001000, 900, 4102444800000, 'ts-user')")
        .update();
    try {
      String row = "$[?(@.username == 'ts-user')]";
      mvc.perform(get("/api/v1/users/sessions").with(admin())).andExpect(status().isOk())
          .andExpect(jsonPath(row + ".createdAt").value("2001-09-09T01:46:40Z"))
          .andExpect(jsonPath(row + ".lastAccessAt").value("2001-09-09T01:46:41Z"))
          .andExpect(jsonPath(row + ".expiresAt").value("2100-01-01T00:00:00Z"));
    } finally {
      jdbc.sql("DELETE FROM SPRING_SESSION WHERE PRIMARY_ID = '33333333-3333-3333-3333-333333333333'").update();
    }
  }
}
