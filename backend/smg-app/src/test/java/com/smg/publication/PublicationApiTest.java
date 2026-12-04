package com.smg.publication;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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

/** HTTP boundary: VIEW_ASSESSMENTS, parameter validation, unknown ids, and no way to change a snapshot. Writes nothing. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PublicationApiTest {
  @Autowired MockMvc mvc;

  MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, String permission) {
    return b.with(user("t24-viewer").authorities(() -> permission)).cookie(new Cookie("XSRF-TOKEN", "t"))
        .header("X-XSRF-TOKEN", "t").contentType(MediaType.APPLICATION_JSON);
  }

  @Test
  void readsNeedViewAssessments() throws Exception {
    for (String url : new String[] {"/api/v1/profiles/current", "/api/v1/runs/1/results", "/api/v1/snapshots",
        "/api/v1/snapshots/1/results"}) {
      mvc.perform(as(get(url), "RUN_ASSESSMENT")).andExpect(status().isForbidden());
    }
    mvc.perform(as(get("/api/v1/profiles/current"), "VIEW_ASSESSMENTS")).andExpect(status().isOk());
    mvc.perform(as(get("/api/v1/snapshots"), "VIEW_ASSESSMENTS")).andExpect(status().isOk());
  }

  @Test
  void invalidParametersAndUnknownIdsAreRefused() throws Exception {
    mvc.perform(as(get("/api/v1/snapshots?size=0"), "VIEW_ASSESSMENTS")).andExpect(status().isBadRequest());
    mvc.perform(as(get("/api/v1/snapshots?size=201"), "VIEW_ASSESSMENTS")).andExpect(status().isBadRequest());
    mvc.perform(as(get("/api/v1/profiles/current?page=-1"), "VIEW_ASSESSMENTS")).andExpect(status().isBadRequest());
    mvc.perform(as(get("/api/v1/profiles/current?developerId=0"), "VIEW_ASSESSMENTS"))
        .andExpect(status().isBadRequest());
    for (String bad : new String[] {"technologyId=0", "projectId=-1", "teamId=0", "eciMin=-1", "eciMax=101",
        "eciMin=x", "asOfFrom=2026-13-01", "asOfFrom=2026-06-02&asOfTo=2026-06-01", "eciMin=50&eciMax=10"}) {
      mvc.perform(as(get("/api/v1/profiles/current?" + bad), "VIEW_ASSESSMENTS")).andExpect(status().isBadRequest());
    }
    mvc.perform(as(get("/api/v1/profiles/current?technologyId=1&projectId=1&teamId=1&asOfFrom=2026-06-01"
        + "&asOfTo=2026-06-02&eciMin=0&eciMax=100"), "VIEW_ASSESSMENTS")).andExpect(status().isOk());
    mvc.perform(as(get("/api/v1/runs/999999999/results"), "VIEW_ASSESSMENTS")).andExpect(status().isNotFound());
    mvc.perform(as(get("/api/v1/snapshots/999999999/results"), "VIEW_ASSESSMENTS")).andExpect(status().isNotFound());
  }

  /** Invariant 5: snapshots and their results are insert-only; the API offers no update or delete. */
  @Test
  void snapshotsCannotBeUpdatedOrDeleted() throws Exception {
    for (MockHttpServletRequestBuilder b : new MockHttpServletRequestBuilder[] {put("/api/v1/snapshots"),
        delete("/api/v1/snapshots"), put("/api/v1/snapshots/1/results"), delete("/api/v1/snapshots/1/results")}) {
      mvc.perform(as(b.content("{}"), "VIEW_ASSESSMENTS")).andExpect(status().isMethodNotAllowed());
    }
    for (MockHttpServletRequestBuilder b : new MockHttpServletRequestBuilder[] {put("/api/v1/snapshots/1"),
        delete("/api/v1/snapshots/1")}) {
      mvc.perform(as(b.content("{}"), "VIEW_ASSESSMENTS")).andExpect(status().isNotFound());
    }
  }
}
