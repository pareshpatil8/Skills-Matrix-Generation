package com.smg.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.Arrays;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Identity and team APIs: permissions, validation, audit. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class IdentityApiTest {
  static final String MANAGE = "MANAGE_SOURCES";
  static final String VIEW = "VIEW_ASSESSMENTS";

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  long endpoint;
  long ann;
  long bob;

  @BeforeEach
  void seed() {
    for (String t : new String[] {"team_member", "team", "contribution_link", "attribution_state", "developer_alias"}) {
      jdbc.sql("DELETE FROM " + t).update();
    }
    jdbc.sql("UPDATE developer SET merged_into_id = NULL, status = 'ACTIVE'").update();
    jdbc.sql("DELETE FROM developer").update();
    String name = "id-" + System.nanoTime();
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql("INSERT INTO source_endpoint (kind, name, base_url) VALUES ('GITLAB', ?, ?)")
        .params(name, "https://" + name + ".example.internal").update(key, "id");
    endpoint = key.getKey().longValue();
    ann = developer(1, "ann");
    bob = developer(2, "bob");
  }

  long developer(long gitlabId, String username) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql("INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) VALUES (?, ?, ?, ?)")
        .params(endpoint, gitlabId, username, username.toUpperCase()).update(key, "id");
    return key.getKey().longValue();
  }

  ResultActions send(MockHttpServletRequestBuilder b, String json, String... permissions) throws Exception {
    MockHttpServletRequestBuilder req = b.with(user("mgr").authorities(Arrays.stream(permissions)
        .map(p -> (GrantedAuthority) () -> p).toArray(GrantedAuthority[]::new)))
        .cookie(new Cookie("XSRF-TOKEN", "t")).header("X-XSRF-TOKEN", "t").contentType(MediaType.APPLICATION_JSON);
    return mvc.perform(json == null ? req : req.content(json));
  }

  long audits(String action, String outcome) {
    return jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = ? AND outcome = ?").params(action, outcome)
        .query(Long.class).single();
  }

  long audits(String action, long target) {
    return jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = ? AND target_id = ? AND actor_name = 'mgr'")
        .params(action, String.valueOf(target)).query(Long.class).single();
  }

  String column(String sql, long id) {
    return jdbc.sql(sql).param(id).query(String.class).single();
  }

  long alias(Long developer, String value) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql("INSERT INTO developer_alias (developer_id, alias_type, alias_value, verification, basis) "
        + "VALUES (?, 'EMAIL', ?, 'UNVERIFIED', 'NAME_MATCH')").params(developer, value).update(key, "id");
    return key.getKey().longValue();
  }

  @Test
  void readersSeeDevelopersAndCoverageButCannotDecide() throws Exception {
    send(get("/api/v1/identity/developers?q=AN"), null, VIEW).andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].username").value("ann"));
    send(get("/api/v1/identity/developers"), null, MANAGE).andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(2));
    send(get("/api/v1/identity/developers?q=" + "x".repeat(101)), null, VIEW).andExpect(status().isBadRequest());
    send(get("/api/v1/identity/developers/" + ann + "/coverage"), null, VIEW).andExpect(status().isOk())
        .andExpect(jsonPath("$.developerId").value(ann)).andExpect(jsonPath("$.creditedContributions").value(0));
    send(get("/api/v1/identity/developers/424242/coverage"), null, VIEW).andExpect(status().isNotFound());
    send(get("/api/v1/identity/coverage"), null, VIEW).andExpect(status().isOk())
        .andExpect(jsonPath("$.unattributableContributions").value(0));
    send(get("/api/v1/identity/developers"), null).andExpect(status().isForbidden());
    long a = alias(ann, "ann@x.io");
    send(get("/api/v1/identity/aliases"), null, VIEW).andExpect(status().isForbidden());
    send(post("/api/v1/identity/aliases/" + a + "/verify"), "{}", VIEW).andExpect(status().isForbidden());
    send(post("/api/v1/identity/aliases/" + a + "/reject"), null, VIEW).andExpect(status().isForbidden());
    send(post("/api/v1/identity/developers/" + bob + "/merge"), "{\"intoDeveloperId\":" + ann + "}", VIEW)
        .andExpect(status().isForbidden());
    assertThat(audits("ACCESS_DENIED", "DENIED")).isPositive();
    assertThat(jdbc.sql("SELECT verification FROM developer_alias WHERE id = ?").param(a).query(String.class).single())
        .isEqualTo("UNVERIFIED");
  }

  @Test
  void managersVerifyRejectAndMergeWithAudit() throws Exception {
    long a = alias(ann, "ann@x.io");
    long b = alias(null, "who@x.io");
    send(get("/api/v1/identity/aliases"), null, MANAGE).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));
    send(get("/api/v1/identity/aliases?verification=BOGUS"), null, MANAGE).andExpect(status().isBadRequest());
    send(post("/api/v1/identity/aliases/" + a + "/verify"), "{}", MANAGE).andExpect(status().isNoContent());
    send(get("/api/v1/identity/aliases?verification=VERIFIED"), null, MANAGE).andExpect(status().isOk())
        .andExpect(jsonPath("$[0].reviewedBy").value("mgr"));
    send(post("/api/v1/identity/aliases/" + b + "/verify"), "{}", MANAGE).andExpect(status().isBadRequest());
    send(post("/api/v1/identity/aliases/" + b + "/reject"), null, MANAGE).andExpect(status().isNoContent());
    send(post("/api/v1/identity/developers/" + bob + "/merge"), "{}", MANAGE).andExpect(status().isBadRequest());
    send(post("/api/v1/identity/developers/" + bob + "/merge"), "{\"intoDeveloperId\":" + ann + "}", MANAGE)
        .andExpect(status().isNoContent());
    assertThat(audits("IDENTITY_ALIAS_VERIFIED", a)).isEqualTo(1);
    assertThat(audits("IDENTITY_ALIAS_REJECTED", b)).isEqualTo(1);
    assertThat(audits("DEVELOPER_MERGED", bob)).isEqualTo(1);
    assertThat(column("SELECT verification FROM developer_alias WHERE id = ?", a)).isEqualTo("VERIFIED");
    assertThat(column("SELECT verification FROM developer_alias WHERE id = ?", b)).isEqualTo("REJECTED");
    assertThat(column("SELECT status FROM developer WHERE id = ?", bob)).isEqualTo("MERGED");
  }

  @Test
  void teamCrudWithDatedMemberships() throws Exception {
    String loc = send(post("/api/v1/teams"), "{\"name\":\" Platform \",\"description\":\"core\"}", MANAGE)
        .andExpect(status().isCreated()).andReturn().getResponse().getHeader("Location");
    long team = Long.parseLong(loc.substring(loc.lastIndexOf('/') + 1));
    send(post("/api/v1/teams"), "{\"name\":\"Platform\"}", MANAGE).andExpect(status().isConflict());
    send(post("/api/v1/teams"), "{\"name\":\" \"}", MANAGE).andExpect(status().isBadRequest());
    send(post("/api/v1/teams"), "{\"name\":\"x\",\"description\":\"" + "d".repeat(501) + "\"}", MANAGE)
        .andExpect(status().isBadRequest());
    send(post("/api/v1/teams"), "{\"name\":\"Other\"}", VIEW).andExpect(status().isForbidden());
    send(post("/api/v1/teams"), "{\"name\":\"Apps\"}", MANAGE).andExpect(status().isCreated());
    send(get("/api/v1/teams"), null, VIEW).andExpect(status().isOk()).andExpect(jsonPath("$[0].name").value("Apps"))
        .andExpect(jsonPath("$[1].name").value("Platform")).andExpect(jsonPath("$[1].description").value("core"));
    send(put("/api/v1/teams/" + team), "{\"name\":\"Apps\"}", MANAGE).andExpect(status().isConflict());
    send(put("/api/v1/teams/424242"), "{\"name\":\"Nope\"}", MANAGE).andExpect(status().isNotFound());
    send(put("/api/v1/teams/" + team), "{\"name\":\"Core\",\"description\":null}", MANAGE).andExpect(status().isNoContent());

    String members = "/api/v1/teams/" + team + "/members";
    send(post(members), "{\"developerId\":" + ann + ",\"validFrom\":\"2026-01-01\",\"validTo\":\"2026-07-01\"}", MANAGE)
        .andExpect(status().isCreated())
        .andExpect(r -> assertThat(r.getResponse().getHeader("Location")).endsWith(members + "/" + ann + "/2026-01-01"));
    send(post(members), "{\"developerId\":" + ann + ",\"validFrom\":\"2026-06-30\"}", MANAGE).andExpect(status().isConflict());
    send(post(members), "{\"developerId\":" + ann + ",\"validFrom\":\"2025-06-01\",\"validTo\":\"2026-01-02\"}", MANAGE)
        .andExpect(status().isConflict());
    send(post(members), "{\"developerId\":" + ann + ",\"validFrom\":\"2026-07-01\"}", MANAGE).andExpect(status().isCreated());
    send(post(members), "{\"developerId\":" + ann + ",\"validFrom\":\"2025-01-01\",\"validTo\":\"2026-01-01\"}", MANAGE)
        .andExpect(status().isCreated());
    send(post(members), "{\"developerId\":" + bob + ",\"validFrom\":\"2026-03-01\",\"validTo\":\"2026-03-01\"}", MANAGE)
        .andExpect(status().isBadRequest());
    send(post(members), "{\"validFrom\":\"2026-03-01\"}", MANAGE).andExpect(status().isBadRequest());
    send(post(members), "{\"developerId\":424242,\"validFrom\":\"2026-03-01\"}", MANAGE).andExpect(status().isNotFound());
    send(post("/api/v1/teams/424242/members"), "{\"developerId\":" + bob + ",\"validFrom\":\"2026-03-01\"}", MANAGE)
        .andExpect(status().isNotFound());
    send(post(members), "{\"developerId\":" + bob + ",\"validFrom\":\"2026-03-01\"}", VIEW).andExpect(status().isForbidden());
    send(post(members), "{\"developerId\":" + bob + ",\"validFrom\":\"2026-03-01\"}", MANAGE).andExpect(status().isCreated());

    send(get(members + "?asOf=2026-05-01"), null, VIEW).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
        .andExpect(jsonPath("$[0].developerId").value(ann)).andExpect(jsonPath("$[0].validFrom").value("2026-01-01"));
    send(get(members + "?asOf=2026-07-01"), null, VIEW).andExpect(jsonPath("$.length()").value(2))
        .andExpect(jsonPath("$[0].validFrom").value("2026-07-01"));
    send(get(members + "?asOf=2026-02-28"), null, VIEW).andExpect(jsonPath("$.length()").value(1));
    send(get(members), null, VIEW).andExpect(jsonPath("$.length()").value(4));

    // end bob's open period; an end that would overlap ann's later period is refused
    String bobPeriod = members + "/" + bob + "/2026-03-01";
    send(put(bobPeriod), "{\"validTo\":\"2026-04-01\"}", MANAGE).andExpect(status().isNoContent());
    send(get(members + "?asOf=2026-05-01"), null, VIEW).andExpect(jsonPath("$.length()").value(1));
    String annFirst = members + "/" + ann + "/2025-01-01";
    send(put(annFirst), "{\"validTo\":\"2026-02-01\"}", MANAGE).andExpect(status().isConflict());
    send(put(annFirst), "{\"validTo\":\"2025-06-01\"}", MANAGE).andExpect(status().isNoContent());
    send(put(members + "/" + bob + "/2020-01-01"), "{\"validTo\":null}", MANAGE).andExpect(status().isNotFound());
    send(put(bobPeriod), "{\"validTo\":null}", VIEW).andExpect(status().isForbidden());
    send(put("/api/v1/teams/424242/members/" + bob + "/2026-03-01"), "{\"validTo\":null}", MANAGE)
        .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail").value("Unknown team"));

    send(delete("/api/v1/teams/" + team), null, MANAGE).andExpect(status().isConflict());
    for (String p : new String[] {bobPeriod, annFirst, members + "/" + ann + "/2026-01-01", members + "/" + ann + "/2026-07-01"}) {
      send(delete(p), null, MANAGE).andExpect(status().isNoContent());
    }
    send(delete(bobPeriod), null, MANAGE).andExpect(status().isNotFound());
    send(delete("/api/v1/teams/" + team), null, VIEW).andExpect(status().isForbidden());
    send(delete("/api/v1/teams/" + team), null, MANAGE).andExpect(status().isNoContent());
    send(delete("/api/v1/teams/" + team), null, MANAGE).andExpect(status().isNotFound());
    assertThat(audits("TEAM_CREATED", team)).isEqualTo(1);
    assertThat(audits("TEAM_UPDATED", team)).isEqualTo(1);
    assertThat(audits("TEAM_DELETED", team)).isEqualTo(1);
    assertThat(audits("TEAM_MEMBER_ADDED", team)).isEqualTo(4);
    assertThat(audits("TEAM_MEMBER_UPDATED", team)).isEqualTo(2);
    assertThat(audits("TEAM_MEMBER_REMOVED", team)).isEqualTo(4);
    assertThat(jdbc.sql("SELECT reason FROM audit_event WHERE action = 'TEAM_MEMBER_UPDATED' ORDER BY id DESC FETCH FIRST "
        + "1 ROWS ONLY").query(String.class).single()).isEqualTo("developer " + ann + " 2025-01-01..2025-06-01");
  }

  @Test
  void mergedDeveloperJoinsTeamsAsItsCanonicalProfile() throws Exception {
    jdbc.sql("UPDATE developer SET status = 'MERGED', merged_into_id = ? WHERE id = ?").params(ann, bob).update();
    String loc = send(post("/api/v1/teams"), "{\"name\":\"T\"}", MANAGE).andReturn().getResponse().getHeader("Location");
    String members = loc + "/members";
    send(post(members), "{\"developerId\":" + bob + ",\"validFrom\":\"2026-01-01\"}", MANAGE).andExpect(status().isCreated());
    send(get(members), null, MANAGE).andExpect(jsonPath("$[0].developerId").value(ann))
        .andExpect(jsonPath("$[0].validTo").doesNotExist());
  }
}
