package com.smg.publication;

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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** HTTP boundary of progression and ratings: permissions, body and parameter validation, unknown ids. Writes nothing. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProgressionApiTest {
  static final String RATING = "{\"kind\":\"OFFICIAL\",\"rating\":7.5,\"rationale\":\"r\"}";
  @Autowired MockMvc mvc;

  MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, String permission) {
    return b.with(user("t25-viewer").authorities(() -> permission)).cookie(new Cookie("XSRF-TOKEN", "t"))
        .header("X-XSRF-TOKEN", "t").contentType(MediaType.APPLICATION_JSON);
  }

  @Test
  void eachEndpointNeedsItsPermission() throws Exception {
    mvc.perform(as(get("/api/v1/developers/1/progression?competencyId=1"), "RUN_ASSESSMENT"))
        .andExpect(status().isForbidden());
    mvc.perform(as(get("/api/v1/competency-results/1/ratings"), "RUN_ASSESSMENT")).andExpect(status().isForbidden());
    for (String permission : new String[] {"APPROVE_OFFICIAL_RATING", "VIEW_ASSESSMENTS"}) { // R6 #8
      mvc.perform(as(post("/api/v1/competency-results/1/ratings").content(RATING), permission))
          .andExpect(status().isForbidden());
    }
    for (String action : new String[] {"approve", "reject"}) {
      mvc.perform(as(post("/api/v1/ratings/1/" + action).content("{\"rationale\":\"r\"}"), "VIEW_ASSESSMENTS"))
          .andExpect(status().isForbidden());
    }
  }

  @Test
  void invalidInputAndUnknownIdsAreRefused() throws Exception {
    mvc.perform(as(get("/api/v1/developers/1/progression"), "VIEW_ASSESSMENTS")).andExpect(status().isBadRequest());
    mvc.perform(as(get("/api/v1/developers/1/progression?competencyId=0"), "VIEW_ASSESSMENTS"))
        .andExpect(status().isBadRequest());
    mvc.perform(as(get("/api/v1/developers/1/progression?competencyId=1&size=201"), "VIEW_ASSESSMENTS"))
        .andExpect(status().isBadRequest());
    mvc.perform(as(get("/api/v1/developers/999999999/progression?competencyId=1"), "VIEW_ASSESSMENTS"))
        .andExpect(status().isNotFound());
    mvc.perform(as(get("/api/v1/competency-results/999999999/ratings"), "VIEW_ASSESSMENTS"))
        .andExpect(status().isNotFound());
    for (String body : new String[] {"{\"kind\":\"PEER\",\"rating\":5,\"rationale\":\"r\"}",
        "{\"kind\":\"SELF\",\"rating\":10.5,\"rationale\":\"r\"}", "{\"kind\":\"SELF\",\"rating\":5,\"rationale\":\" \"}",
        "{\"kind\":\"SELF\",\"rating\":5.555,\"rationale\":\"r\"}", "{\"rating\":5,\"rationale\":\"r\"}"}) {
      mvc.perform(as(post("/api/v1/competency-results/1/ratings").content(body), "RATE_RESULTS"))
          .andExpect(status().isBadRequest());
    }
    mvc.perform(as(post("/api/v1/ratings/1/approve").content("{\"rationale\":\"\"}"), "APPROVE_OFFICIAL_RATING"))
        .andExpect(status().isBadRequest());
    mvc.perform(as(post("/api/v1/ratings/999999999/reject").content("{\"rationale\":\"r\"}"),
        "APPROVE_OFFICIAL_RATING")).andExpect(status().isNotFound());
  }
}
