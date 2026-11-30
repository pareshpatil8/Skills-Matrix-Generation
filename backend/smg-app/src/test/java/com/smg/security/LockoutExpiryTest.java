package com.smg.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** T34: lockout expires after smg.security.lockout-duration (injected clock); admin unlock; counter reset. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class LockoutExpiryTest {
  static final String BAD = "Wr0ng-Passw0rd!";
  static final AtomicInteger SEQ = new AtomicInteger();
  static final Instant T0 = Instant.parse("2030-01-01T00:00:00Z");

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired UserService users;
  @MockitoBean Clock clock;

  void now(Instant t) {
    when(clock.instant()).thenReturn(t);
  }

  String lockedUser() throws Exception {
    now(T0);
    String name = "lock" + SEQ.incrementAndGet() + "-" + System.nanoTime() % 100000;
    users.create(name, "Name", SecurityTest.PW, List.of(), "admin");
    for (int i = 0; i < 3; i++) {
      login(name, BAD);
    }
    assertThat(state(name)).isEqualTo("LOCKED/3");
    return name;
  }

  int login(String name, String pw) throws Exception {
    MockHttpServletRequestBuilder r = SecurityTest.loginRequest(name, pw).with(SecurityTest.xsrf());
    return mvc.perform(r).andReturn().getResponse().getStatus();
  }

  String state(String name) {
    return jdbc.sql("SELECT status || '/' || failed_login_count FROM app_user WHERE username = ?").param(name)
        .query(String.class).single();
  }

  long audits(String action, String target) {
    return jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = ? AND target_id = ?").params(action, target)
        .query(Long.class).single();
  }

  @Test
  void staysLockedBeforeExpiryThenUnlocksAndResetsCounter() throws Exception {
    String name = lockedUser();
    now(T0.plus(Duration.ofMinutes(15)).minusSeconds(1));
    assertThat(login(name, SecurityTest.PW)).isEqualTo(401); // correct password, still locked, generic 401
    assertThat(state(name)).isEqualTo("LOCKED/3");
    assertThat(audits("AUTO_UNLOCK", name)).isZero();

    now(T0.plus(Duration.ofMinutes(15)));
    assertThat(login(name, BAD)).isEqualTo(401); // unlocked, but a wrong password counts afresh
    assertThat(state(name)).isEqualTo("ACTIVE/1");
    assertThat(audits("AUTO_UNLOCK", name)).isEqualTo(1);
    assertThat(login(name, SecurityTest.PW)).isEqualTo(200);
    assertThat(state(name)).isEqualTo("ACTIVE/0");
    assertThat(jdbc.sql("SELECT COUNT(*) FROM app_user WHERE username = ? AND locked_until IS NULL").param(name)
        .query(Long.class).single()).isEqualTo(1);
  }

  @Test
  void lockedWithoutExpiryNeedsAnAdmin() throws Exception {
    String name = lockedUser();
    jdbc.sql("UPDATE app_user SET locked_until = NULL WHERE username = ?").param(name).update();
    now(T0.plus(Duration.ofDays(365)));
    assertThat(login(name, SecurityTest.PW)).isEqualTo(401);
    assertThat(state(name)).isEqualTo("LOCKED/3");
  }

  @Test
  void adminUnlockIsAuditedAndOnlyForLockedAccounts() throws Exception {
    String name = lockedUser();
    long id = jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(name).query(Long.class).single();
    mvc.perform(post("/api/v1/users/" + id + "/unlock").with(SecurityTest.admin()).with(SecurityTest.xsrf()))
        .andExpect(status().isNoContent());
    assertThat(state(name)).isEqualTo("ACTIVE/0");
    assertThat(audits("ADMIN_UNLOCK", name)).isEqualTo(1);
    assertThat(jdbc.sql("SELECT actor_name FROM audit_event WHERE action = 'ADMIN_UNLOCK' AND target_id = ?")
        .param(name).query(String.class).single()).isEqualTo("admin");
    assertThat(login(name, SecurityTest.PW)).isEqualTo(200);
    mvc.perform(post("/api/v1/users/" + id + "/unlock").with(SecurityTest.admin()).with(SecurityTest.xsrf()))
        .andExpect(status().isConflict());
    mvc.perform(post("/api/v1/users/999999/unlock").with(SecurityTest.admin()).with(SecurityTest.xsrf()))
        .andExpect(status().isNotFound());
  }

  @Test
  void unlockWithoutPermissionIsDeniedAndAudited() throws Exception {
    String name = lockedUser();
    long id = jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(name).query(Long.class).single();
    mvc.perform(post("/api/v1/users/" + id + "/unlock").with(user("viewer").authorities(() -> "VIEW_AUDIT"))
        .with(SecurityTest.xsrf())).andExpect(status().isForbidden());
    assertThat(state(name)).isEqualTo("LOCKED/3");
    assertThat(audits("ACCESS_DENIED", "POST /api/v1/users/" + id + "/unlock")).isEqualTo(1);
    assertThat(audits("ADMIN_UNLOCK", name)).isZero();
  }
}
