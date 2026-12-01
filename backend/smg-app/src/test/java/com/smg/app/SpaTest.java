package com.smg.app;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/** PR-F045: one jar serves the SPA. Anonymous users get the shell and assets; server prefixes stay protected. */
@SpringBootTest(properties = "spring.web.resources.static-locations=classpath:/spa-test/")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SpaTest {
  @Autowired MockMvc mvc;

  @Test
  void clientRoutesForwardToIndexForAnonymousUsers() throws Exception {
    for (String path : new String[] {"/", "/login", "/matrix/team/12", "/apix", "/apix/y"}) {
      mvc.perform(get(path)).andExpect(status().isOk()).andExpect(forwardedUrl("/index.html"));
    }
  }

  @Test
  void shellAndHashedAssetsAreAnonymous() throws Exception {
    mvc.perform(get("/index.html")).andExpect(status().isOk());
    mvc.perform(get("/main-ABC123.js")).andExpect(status().isOk());
  }

  @Test
  void serverPrefixesAreNotRoutes() throws Exception {
    for (String path : new String[] {"/api", "/api/v1/nope", "/actuator", "/actuator/env", "/v3/api-docs", "/swagger-ui/x"}) {
      mvc.perform(get(path)).andExpect(status().isUnauthorized());
    }
  }

  @Test
  @WithMockUser
  void unknownApiPathIsStill404ForSessions() throws Exception {
    mvc.perform(get("/api/v1/nope")).andExpect(status().isNotFound());
  }

  @Test
  void onlyGetIsAnonymous() throws Exception {
    mvc.perform(post("/login")).andExpect(status().isForbidden());
  }
}
