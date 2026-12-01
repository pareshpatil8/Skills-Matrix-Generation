package com.smg.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** R1 Sev3 #1 (lockout race) and #4 (per-client throttling of login and anonymous 403s). Each test uses its own client IP. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class, properties = "smg.security.client-rate-limit=3")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class LoginHardeningTest {
  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired UserService users;
  @MockitoSpyBean AuthenticationManager authManager;

  static RequestPostProcessor from(String ip) {
    return req -> {
      req.setRemoteAddr(ip);
      return req;
    };
  }

  String newUser() {
    String name = "hard" + System.nanoTime() % 1_000_000_000;
    users.create(name, "Name", SecurityTest.PW, List.of(), "admin");
    return name;
  }

  long count(String sql, Object... params) {
    return jdbc.sql(sql).params(params).query(Long.class).single();
  }

  @Test
  void accountLockedDuringThePasswordCheckGetsNoSession() throws Exception {
    String name = newUser();
    doAnswer(inv -> { // a parallel attempt locks the account after the status was read
      Object auth = inv.callRealMethod();
      jdbc.sql("UPDATE app_user SET status = 'LOCKED' WHERE username = ?").param(name).update();
      return auth;
    }).when(authManager).authenticate(any());
    MvcResult r = mvc.perform(SecurityTest.loginRequest(name, SecurityTest.PW).with(SecurityTest.xsrf()).with(from("10.9.0.1")))
        .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.detail").value("Authentication failed")).andReturn();
    assertThat(SecurityTest.setCookie(r, "SESSION")).isNull();
    assertThat(count("SELECT COUNT(*) FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?", name)).isZero();
    assertThat(count("SELECT COUNT(*) FROM audit_event WHERE action = 'LOGIN' AND actor_name = ? AND outcome = 'FAILURE' "
        + "AND reason = 'account not active'", name)).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM audit_event WHERE action = 'LOGIN' AND actor_name = ? AND outcome = 'SUCCESS'", name))
        .isZero();
  }

  @Test
  void loginIsThrottledPerClientWithOneAuditRow() throws Exception {
    String ip = "10.9.0.2";
    for (int i = 0; i < 3; i++) {
      mvc.perform(SecurityTest.loginRequest("nobody-" + i, "x").with(SecurityTest.xsrf()).with(from(ip)))
          .andExpect(status().isUnauthorized());
    }
    for (int i = 0; i < 2; i++) {
      mvc.perform(SecurityTest.loginRequest("nobody-x", "x").with(SecurityTest.xsrf()).with(from(ip)))
          .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.detail").value("Too many requests"));
    }
    assertThat(count("SELECT COUNT(*) FROM audit_event WHERE action = 'RATE_LIMITED' AND target_id = ? AND outcome = 'DENIED' "
        + "AND reason = 'POST /api/v1/auth/login' AND actor_name IS NULL", ip)).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM audit_event WHERE action = 'LOGIN' AND client_address = ?", ip)).isEqualTo(3);
    mvc.perform(SecurityTest.loginRequest("nobody-x", "x").with(SecurityTest.xsrf()).with(from("10.9.0.3")))
        .andExpect(status().isUnauthorized()); // other clients are unaffected
  }

  @Test
  void anonymousForbiddenRequestsAreThrottledButSignedInOnesAreNot() throws Exception {
    String ip = "10.9.0.4";
    for (int i = 0; i < 3; i++) {
      mvc.perform(post("/api/v1/auth/logout").with(from(ip))).andExpect(status().isForbidden());
    }
    mvc.perform(post("/api/v1/auth/logout").with(from(ip))).andExpect(status().isTooManyRequests())
        .andExpect(content().contentType("application/problem+json")).andExpect(jsonPath("$.status").value(429))
        .andExpect(jsonPath("$.title").value("Too Many Requests")).andExpect(jsonPath("$.detail").value("Too many requests"));
    assertThat(count("SELECT COUNT(*) FROM audit_event WHERE action = 'ACCESS_DENIED' AND client_address = ?", ip)).isEqualTo(3);
    assertThat(count("SELECT COUNT(*) FROM audit_event WHERE action = 'RATE_LIMITED' AND target_id = ?", ip)).isEqualTo(1);

    String signedIn = "10.9.0.5";
    for (int i = 0; i < 5; i++) {
      mvc.perform(post("/api/v1/auth/logout").with(user("someone")).with(from(signedIn))).andExpect(status().isForbidden());
    }
    assertThat(count("SELECT COUNT(*) FROM audit_event WHERE action = 'RATE_LIMITED' AND target_id = ?", signedIn)).isZero();
  }
}
