package com.smg.ai;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** UI-14 over HTTP: MANAGE_AI_CONFIG only, and request bodies validated before anything is stored. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AiAdminApiTest {
  static final Cookie XSRF = new Cookie("XSRF-TOKEN", "t");
  static final String MODEL = "\"baseUrl\":\"https://q.internal\",\"model\":\"qwen\",\"maxOutputTokens\":1,"
      + "\"connectTimeoutSeconds\":1,\"requestTimeoutSeconds\":1,\"maxConcurrency\":1";

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;

  @BeforeEach
  void seed() {
    jdbc.sql("INSERT INTO app_user (username, display_name, password_hash) SELECT 't44-ai-admin', 'A', 'x' FROM dual "
        + "WHERE NOT EXISTS (SELECT 1 FROM app_user WHERE username = 't44-ai-admin')").update();
  }

  /** The shared H2 outlives this class and a saved version now reaches any AI adapter in the same JVM (T45). */
  @AfterEach
  void removeSavedVersions() {
    jdbc.sql("DELETE FROM ai_config_version").update();
  }

  ResultActions create(String json, String permission) throws Exception {
    return mvc.perform(post("/api/v1/ai/config-versions").cookie(XSRF).header("X-XSRF-TOKEN", "t")
        .contentType(MediaType.APPLICATION_JSON).content(json).with(user("t44-ai-admin").authorities(() -> permission)));
  }

  @Test
  void onlyAiAdminsReadAndWrite() throws Exception {
    mvc.perform(get("/api/v1/ai/config").with(user("u").authorities(() -> "VIEW_ASSESSMENTS")))
        .andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/ai/config").with(user("u").authorities(() -> "MANAGE_AI_CONFIG")))
        .andExpect(status().isOk()).andExpect(jsonPath("$.plaintextHttpAllowed").value(false))
        .andExpect(jsonPath("$.apiSlots").value(2)).andExpect(jsonPath("$.workers.workers").isNumber());
    create("{\"primary\":{" + MODEL + "}}", "MANAGE_SOURCES").andExpect(status().isForbidden());
    create("{\"primary\":{" + MODEL + "}}", "MANAGE_AI_CONFIG").andExpect(status().isCreated())
        .andExpect(jsonPath("$.id").isNumber());
  }

  @Test
  void invalidBodiesAreRejected() throws Exception {
    for (String bad : List.of("{}", "{\"primary\":{" + MODEL.replace("\"qwen\"", "\" \"") + "}}",
        "{\"primary\":{" + MODEL.replace("\"maxOutputTokens\":1", "\"maxOutputTokens\":0") + "}}",
        "{\"primary\":{" + MODEL.replace("\"requestTimeoutSeconds\":1", "\"requestTimeoutSeconds\":3601") + "}}",
        "{\"primary\":{" + MODEL + "},\"fallback\":{" + MODEL.replace("\"maxConcurrency\":1", "\"maxConcurrency\":0")
            + "}}",
        "{\"primary\":{" + MODEL + "},\"fallbackAuthority\":\"ANYTHING\"}",
        "{\"primary\":{" + MODEL + "},\"credentialAlias\":\"" + "x".repeat(101) + "\"}")) {
      create(bad, "MANAGE_AI_CONFIG").andExpect(status().isBadRequest());
    }
  }
}
