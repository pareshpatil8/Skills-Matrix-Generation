package com.smg.ai;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/** AI health endpoint in the full app, booted in plaintext HTTP mode (D-06 label and startup audit event). */
@SpringBootTest(classes = com.smg.app.SmgApplication.class, properties = {
    "smg.ai.qwen.base-url=http://127.0.0.1:9", "smg.ai.qwen.model=qwen-placeholder-model",
    "smg.ai.qwen.allow-plaintext-http=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AiHealthControllerTest {
  static final String URL = "/api/v1/ai/health";

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;

  @Test
  void aiAdminsAndViewersSeeTransportBreakerSlotsAndLatency() throws Exception {
    for (String authority : new String[] {"MANAGE_AI_CONFIG", "VIEW_ASSESSMENTS"}) {
      mvc.perform(get(URL).with(user("u").authorities(() -> authority)))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.transport").value("HTTP (plaintext)"))
          .andExpect(jsonPath("$.breaker").value("CLOSED"))
          .andExpect(jsonPath("$.slotsInUse").value(0))
          .andExpect(jsonPath("$.lastLatencyMs").doesNotExist());
    }
  }

  @Test
  void othersAreDenied() throws Exception {
    mvc.perform(get(URL).with(user("u").authorities(() -> "RUN_ASSESSMENT"))).andExpect(status().isForbidden());
    mvc.perform(get(URL)).andExpect(status().isUnauthorized());
  }

  @Test
  void plaintextStartupWasAudited() {
    Assertions.assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'AI_TRANSPORT_PLAINTEXT' "
        + "AND category = 'CONFIG'").query(Long.class).single()).isPositive();
  }
}
