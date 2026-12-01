package com.smg.scoring;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** HTTP boundary of the evidence API: VIEW_ASSESSMENTS only, bounded paging. Creates no rows. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EvidenceApiTest {
  @Autowired MockMvc mvc;

  ResultActions fetch(String query, String permission) throws Exception {
    return mvc.perform(get("/api/v1/competency-results/999999999/evidence" + query)
        .with(user("t11-viewer").authorities(() -> permission)));
  }

  @Test
  void needsViewAssessmentsAndAnUnknownResultIsNotFound() throws Exception {
    mvc.perform(get("/api/v1/competency-results/1/evidence")).andExpect(status().isUnauthorized());
    fetch("", "RUN_ASSESSMENT").andExpect(status().isForbidden());
    fetch("", "VIEW_ASSESSMENTS").andExpect(status().isNotFound());
    fetch("?page=0&size=200", "VIEW_ASSESSMENTS").andExpect(status().isNotFound());
  }

  @Test
  void pagingIsBounded() throws Exception {
    for (String bad : new String[] {"?page=-1", "?size=0", "?size=201"}) {
      fetch(bad, "VIEW_ASSESSMENTS").andExpect(status().isBadRequest());
    }
  }
}
