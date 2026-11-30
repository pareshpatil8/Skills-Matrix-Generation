package com.smg.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@WithMockUser // T05: everything but login and health needs a session (SecurityTest covers the 401s)
class AppTest {
  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired ExecutionDomainGuard guard;

  @Test
  void systemInfo() throws Exception {
    mvc.perform(get("/api/v1/system/info"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value("0.1.0-SNAPSHOT"))
        .andExpect(jsonPath("$.profile").value("test"))
        .andExpect(jsonPath("$.executionDomainId").value("smg-test"));
  }

  @Test
  void actuatorExposesHealthAndInfoOnly() throws Exception {
    mvc.perform(get("/actuator/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
    mvc.perform(get("/actuator/info")).andExpect(status().isOk());
    mvc.perform(get("/actuator/env")).andExpect(status().isNotFound());
  }

  @Test
  void notFoundIsProblemDetail() throws Exception {
    mvc.perform(get("/nope"))
        .andExpect(status().isNotFound())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.status").value(404));
  }

  @Test
  void validationIsProblemDetail() throws Exception {
    mvc.perform(post("/probe/validate").with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.status").value(400));
  }

  @Test
  void unexpectedErrorIsGeneric500() throws Exception {
    mvc.perform(get("/probe/boom"))
        .andExpect(status().isInternalServerError())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.status").value(500))
        .andExpect(jsonPath("$.detail").value("Unexpected error"))
        .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("secret"))));
  }

  @Test
  void requestIdIsEchoedAndInMdcAndCleared() throws Exception {
    mvc.perform(get("/probe/mdc").header("X-Request-Id", "abc-1"))
        .andExpect(header().string("X-Request-Id", "abc-1"))
        .andExpect(content().string("abc-1"));
    assertThat(MDC.get("requestId")).isNull();
  }

  @Test
  void requestIdGeneratedWhenAbsentOrMalformed() throws Exception {
    String uuid = "[0-9a-f-]{36}";
    mvc.perform(get("/probe/mdc")).andExpect(header().string("X-Request-Id", org.hamcrest.Matchers.matchesPattern(uuid)));
    mvc.perform(get("/probe/mdc").header("X-Request-Id", "bad id\t!"))
        .andExpect(header().string("X-Request-Id", org.hamcrest.Matchers.matchesPattern(uuid)));
    mvc.perform(get("/probe/mdc").header("X-Request-Id", "a".repeat(65)))
        .andExpect(header().string("X-Request-Id", org.hamcrest.Matchers.matchesPattern(uuid)));
    mvc.perform(get("/probe/mdc").header("X-Request-Id", "a".repeat(64)))
        .andExpect(header().string("X-Request-Id", "a".repeat(64)));
  }

  @Test
  void executionDomainClaimedOnceAndMismatchFailsStartup() {
    assertThat(jdbc.sql("SELECT COUNT(*) FROM execution_domain").query(Integer.class).single()).isEqualTo(1);
    assertThat(jdbc.sql("SELECT domain_id FROM execution_domain").query(String.class).single()).isEqualTo("smg-test");
    guard.run(null); // already matches: no change, no failure
    assertThat(jdbc.sql("SELECT COUNT(*) FROM execution_domain").query(Integer.class).single()).isEqualTo(1);
    jdbc.sql("UPDATE execution_domain SET domain_id = 'other'").update();
    try {
      assertThatThrownBy(() -> guard.run(null))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("'other' owns this schema")
          .hasMessageContaining("'smg-test'");
    } finally {
      jdbc.sql("UPDATE execution_domain SET domain_id = 'smg-test'").update();
    }
  }

  @Test
  void exportsOpenApiSpec() throws Exception {
    String spec = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(spec).contains("/api/v1/system/info", "/api/v1/auth/login", "/api/v1/users", "/api/v1/audit",
        "\"session\"", "X-XSRF-TOKEN").doesNotContain("/probe/");
    Path out = Path.of("../../api/openapi.json");
    Files.createDirectories(out.getParent());
    Files.writeString(out, spec + "\n");
  }
}
