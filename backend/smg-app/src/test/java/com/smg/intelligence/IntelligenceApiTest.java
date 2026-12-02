package com.smg.intelligence;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** HTTP boundary of the intelligence reads and developer roles: permissions, validation, unknown ids. Writes nothing. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class IntelligenceApiTest {
  @Autowired MockMvc mvc;

  MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, String permission) {
    return b.with(user("t27").authorities(() -> permission)).cookie(new Cookie("XSRF-TOKEN", "t"))
        .header("X-XSRF-TOKEN", "t").contentType(MediaType.APPLICATION_JSON);
  }

  @Test
  void readsNeedViewAssessmentsAndRoleChangesNeedManageSources() throws Exception {
    for (String url : new String[] {"/api/v1/teams/1/heatmap", "/api/v1/role-gaps?teamId=1",
        "/api/v1/staffing-insights?competencyIds=1", "/api/v1/developer-roles", "/api/v1/competencies"}) {
      mvc.perform(as(get(url), "RUN_ASSESSMENT")).andExpect(status().isForbidden());
    }
    mvc.perform(as(get("/api/v1/teams/1/heatmap"), "MANAGE_SOURCES")).andExpect(status().isForbidden());
    mvc.perform(as(get("/api/v1/developer-roles"), "VIEW_ASSESSMENTS")).andExpect(status().isOk());
    mvc.perform(as(get("/api/v1/competencies"), "VIEW_ASSESSMENTS")).andExpect(status().isOk());
    mvc.perform(as(get("/api/v1/developer-roles"), "MANAGE_SOURCES")).andExpect(status().isOk());
    mvc.perform(as(post("/api/v1/developer-roles").content("{\"developerId\":1,\"roleCode\":\"DEV\","
        + "\"validFrom\":\"2026-01-01\"}"), "VIEW_ASSESSMENTS")).andExpect(status().isForbidden());
    mvc.perform(as(get("/api/v1/staffing-insights?competencyIds=999999999"), "VIEW_ASSESSMENTS"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.candidates.total").value(0))
        .andExpect(jsonPath("$.lowEciThreshold").value(50)); // application.yml default
  }

  @Test
  void invalidParametersAndUnknownIdsAreRefused() throws Exception {
    String view = "VIEW_ASSESSMENTS";
    mvc.perform(as(get("/api/v1/teams/999999999/heatmap"), view)).andExpect(status().isNotFound());
    mvc.perform(as(get("/api/v1/teams/1/heatmap?size=201"), view)).andExpect(status().isBadRequest());
    mvc.perform(as(get("/api/v1/role-gaps"), view)).andExpect(status().isBadRequest());
    mvc.perform(as(get("/api/v1/role-gaps?developerId=0"), view)).andExpect(status().isBadRequest());
    mvc.perform(as(get("/api/v1/role-gaps?developerId=999999999"), view)).andExpect(status().isNotFound());
    mvc.perform(as(get("/api/v1/staffing-insights"), view)).andExpect(status().isBadRequest());
    mvc.perform(as(get("/api/v1/staffing-insights?competencyIds=0"), view)).andExpect(status().isBadRequest());
    mvc.perform(as(get("/api/v1/staffing-insights?competencyIds=1&minLevel=11"), view))
        .andExpect(status().isBadRequest());
    mvc.perform(as(get("/api/v1/developer-roles?developerId=0"), view)).andExpect(status().isBadRequest());
    String manage = "MANAGE_SOURCES";
    mvc.perform(as(post("/api/v1/developer-roles").content("{\"developerId\":1,\"roleCode\":\" \","
        + "\"validFrom\":\"2026-01-01\"}"), manage)).andExpect(status().isBadRequest());
    mvc.perform(as(post("/api/v1/developer-roles").content("{\"developerId\":1,\"roleCode\":\"DEV\"}"), manage))
        .andExpect(status().isBadRequest());
    mvc.perform(as(post("/api/v1/developer-roles").content("{\"developerId\":999999999,\"roleCode\":\"DEV\","
        + "\"validFrom\":\"2026-01-01\"}"), manage)).andExpect(status().isNotFound());
  }
}
