package com.smg.evidence;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** PR-F051 over HTTP: MANAGE_AI_CONFIG only, sample size 1..1000; the test profile has no primary Qwen (409). */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CapacityBenchmarkApiTest {
  static final Cookie XSRF = new Cookie("XSRF-TOKEN", "t");

  @Autowired MockMvc mvc;

  ResultActions start(String json, String permission) throws Exception {
    return mvc.perform(post("/api/v1/ai/capacity-benchmarks").cookie(XSRF).header("X-XSRF-TOKEN", "t")
        .contentType(MediaType.APPLICATION_JSON).content(json).with(user("t58").authorities(() -> permission)));
  }

  @Test
  void onlyAiAdminsQueueAndReadValidatedRequests() throws Exception {
    mvc.perform(get("/api/v1/ai/capacity-benchmarks").with(user("t58").authorities(() -> "RUN_ASSESSMENT")))
        .andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/ai/capacity-benchmarks").with(user("t58").authorities(() -> "MANAGE_AI_CONFIG")))
        .andExpect(status().isOk());
    start("{\"sampleSize\":5}", "RUN_ASSESSMENT").andExpect(status().isForbidden());
    start("{\"sampleSize\":0}", "MANAGE_AI_CONFIG").andExpect(status().isBadRequest());
    start("{\"sampleSize\":1001}", "MANAGE_AI_CONFIG").andExpect(status().isBadRequest());
    start("{\"sampleSize\":5}", "MANAGE_AI_CONFIG").andExpect(status().isConflict());
  }
}
