package com.smg.taxonomy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.smg.taxonomy.Taxonomy.Comp;
import com.smg.taxonomy.Taxonomy.Ind;
import com.smg.taxonomy.Taxonomy.Model;
import com.smg.taxonomy.Taxonomy.Target;
import com.smg.taxonomy.Taxonomy.Tech;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** PR-F006: emerging-skill candidates are proposals only until an approver adds them to a DRAFT. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TaxonomyCandidateTest {
  static final String API = "/api/v1/taxonomy/candidates";
  static final String MANAGE = "MANAGE_TAXONOMY";
  static final String APPROVE = "APPROVE_METHODOLOGY";
  static final AtomicInteger SEQ = new AtomicInteger();
  static final Model BASE = new Model(List.of(new Tech("JAVA", "Java")), List.of(new Comp("JAVA", "SPRING", "Spring")),
      List.of(new Ind("SPRING", "DI", "DI", null)), List.of(new Target("SENIOR", "SPRING", 5)));

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired TaxonomyService taxonomy;

  @BeforeEach
  void wipe() {
    for (String t : List.of("methodology_version", "role_target", "competency_indicator", "skill_candidate", "competency",
        "technology", "taxonomy_version")) {
      jdbc.sql("DELETE FROM " + t).update();
    }
  }

  ResultActions send(MockHttpServletRequestBuilder b, String json, String... permissions) throws Exception {
    return sendAs("admin", b, json, permissions);
  }

  ResultActions sendAs(String username, MockHttpServletRequestBuilder b, String json, String... permissions)
      throws Exception {
    return mvc.perform(b.with(user(username).authorities(java.util.Arrays.stream(permissions)
        .map(p -> (org.springframework.security.core.GrantedAuthority) () -> p).toList()))
        .cookie(new Cookie("XSRF-TOKEN", "t")).header("X-XSRF-TOKEN", "t").contentType(MediaType.APPLICATION_JSON)
        .content(json));
  }

  static String proposal(String tech, String code) {
    return "{\"technologyCode\":\"" + tech + "\",\"code\":\"" + code + "\",\"name\":\"Kafka streams\","
        + "\"rationale\":\"seen in 14 repos\",\"evidenceCount\":14}";
  }

  long propose(String tech, String code) throws Exception {
    String loc = sendAs("proposer", post(API), proposal(tech, code), MANAGE).andExpect(status().isCreated()).andReturn().getResponse()
        .getHeader("Location");
    return Long.parseLong(loc.substring(loc.lastIndexOf('/') + 1));
  }

  long draft() {
    return taxonomy.createDraft("draft" + SEQ.incrementAndGet(), BASE, "TEST", null, "author");
  }

  String statusOf(long id) {
    return jdbc.sql("SELECT status FROM skill_candidate WHERE id = ?").param(id).query(String.class).single();
  }

  long audits(String action, long id) {
    return audits(action, id, "admin", "SUCCESS");
  }

  long audits(String action, long id, String actor, String outcome) {
    return jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = ? AND target_id = ? AND target_type = 'CANDIDATE' "
        + "AND category = 'CONFIG' AND actor_name = ? AND outcome = ?")
        .params(action, String.valueOf(id), actor, outcome).query(Long.class).single();
  }

  @Test
  void aProposedCandidateIsListedAuditedAndNotACompetency() throws Exception {
    long active = draft();
    taxonomy.activate(active, "admin");
    long id = propose("JAVA", "KAFKA_STREAMS");
    assertThat(statusOf(id)).isEqualTo("PROPOSED");
    assertThat(audits("CANDIDATE_PROPOSED", id, "proposer", "SUCCESS")).isOne();
    assertThat(jdbc.sql("SELECT COUNT(*) FROM competency WHERE code = 'KAFKA_STREAMS'").query(Long.class).single()).isZero();
    assertThat(taxonomy.active().model().competencies()).extracting(Comp::code).containsExactly("SPRING");
    send(get(API), "", MANAGE).andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(id))
        .andExpect(jsonPath("$[0].status").value("PROPOSED")).andExpect(jsonPath("$[0].evidenceCount").value(14))
        .andExpect(jsonPath("$[0].proposedBy").value("proposer")).andExpect(jsonPath("$[0].technologyCode").value("JAVA"))
        .andExpect(jsonPath("$[0].rationale").value("seen in 14 repos"))
        .andExpect(jsonPath("$[0].decidedBy").doesNotExist());
  }

  @Test
  void approvalAddsTheCompetencyToTheDraftOnly() throws Exception {
    long active = draft();
    taxonomy.activate(active, "admin");
    long draft = draft();
    long id = propose("JAVA", "KAFKA_STREAMS");
    send(post(API + "/" + id + "/approve"), "{\"draftVersionId\":" + draft + "}", APPROVE).andExpect(status().isNoContent());
    assertThat(statusOf(id)).isEqualTo("APPROVED");
    assertThat(taxonomy.tree(draft).model().competencies()).contains(new Comp("JAVA", "KAFKA_STREAMS", "Kafka streams"));
    assertThat(taxonomy.tree(active).model().competencies()).extracting(Comp::code).containsExactly("SPRING");
    assertThat(jdbc.sql("SELECT decided_by FROM skill_candidate WHERE id = ?").param(id).query(String.class).single())
        .isEqualTo("admin");
    assertThat(jdbc.sql("SELECT taxonomy_version_id FROM skill_candidate WHERE id = ?").param(id).query(Long.class).single())
        .isEqualTo(draft);
    assertThat(jdbc.sql("SELECT decided_at FROM skill_candidate WHERE id = ?").param(id).query(Object.class).single())
        .isNotNull();
    assertThat(audits("CANDIDATE_APPROVED", id)).isOne();
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'COMPETENCY_CREATED' AND target_id = ?")
        .param(String.valueOf(draft)).query(Long.class).single()).isOne();
    send(post(API + "/" + id + "/approve"), "{\"draftVersionId\":" + draft + "}", APPROVE).andExpect(status().isConflict());
    send(post(API + "/" + id + "/reject"), "", APPROVE).andExpect(status().isConflict());
    assertThat(statusOf(id)).isEqualTo("APPROVED");
    long other = draft(); // a second approval elsewhere is refused and rolls its own change back
    send(post(API + "/" + id + "/approve"), "{\"draftVersionId\":" + other + "}", APPROVE).andExpect(status().isConflict());
    assertThat(taxonomy.tree(other).model().competencies()).hasSize(1);
    assertThat(audits("CANDIDATE_APPROVED", id)).isOne();
  }

  /** R5 #2: four-eyes; the proposer's own approval is refused, audited as DENIED and changes nothing. */
  @Test
  void theProposerCannotApproveTheirOwnCandidate() throws Exception {
    long draft = draft();
    long id = propose("JAVA", "KAFKA_STREAMS");
    sendAs("proposer", post(API + "/" + id + "/approve"), "{\"draftVersionId\":" + draft + "}", APPROVE)
        .andExpect(status().isForbidden());
    assertThat(statusOf(id)).isEqualTo("PROPOSED");
    assertThat(taxonomy.tree(draft).model().competencies()).hasSize(1);
    assertThat(audits("CANDIDATE_APPROVED", id, "proposer", "DENIED")).isOne();
    send(post(API + "/" + id + "/approve"), "{\"draftVersionId\":" + draft + "}", APPROVE).andExpect(status().isNoContent());
  }

  @Test
  void aFailedApprovalLeavesTheCandidateProposed() throws Exception {
    long active = draft();
    taxonomy.activate(active, "admin");
    long draft = draft();
    long unknownTechnology = propose("NOPE", "KAFKA_STREAMS");
    long duplicate = propose("JAVA", "SPRING");
    long id = propose("JAVA", "KAFKA_STREAMS");
    String body = "{\"draftVersionId\":" + draft + "}";
    send(post(API + "/" + unknownTechnology + "/approve"), body, APPROVE).andExpect(status().isBadRequest());
    send(post(API + "/" + duplicate + "/approve"), body, APPROVE).andExpect(status().isConflict());
    send(post(API + "/" + id + "/approve"), "{\"draftVersionId\":" + active + "}", APPROVE).andExpect(status().isConflict());
    send(post(API + "/" + id + "/approve"), "{\"draftVersionId\":999999}", APPROVE).andExpect(status().isNotFound());
    send(post(API + "/" + id + "/approve"), "{}", APPROVE).andExpect(status().isBadRequest());
    for (long c : new long[] {unknownTechnology, duplicate, id}) {
      assertThat(statusOf(c)).isEqualTo("PROPOSED");
      assertThat(audits("CANDIDATE_APPROVED", c)).isZero();
    }
    assertThat(taxonomy.tree(draft).model().competencies()).hasSize(1);
    assertThat(taxonomy.tree(active).model().competencies()).hasSize(1);
  }

  @Test
  void rejectionIsFinalAndRecorded() throws Exception {
    long draft = draft();
    long id = propose("JAVA", "KAFKA_STREAMS");
    send(post(API + "/" + id + "/reject"), "", APPROVE).andExpect(status().isNoContent());
    assertThat(statusOf(id)).isEqualTo("REJECTED");
    assertThat(jdbc.sql("SELECT decided_by FROM skill_candidate WHERE id = ?").param(id).query(String.class).single())
        .isEqualTo("admin");
    assertThat(jdbc.sql("SELECT taxonomy_version_id FROM skill_candidate WHERE id = ?").param(id).query(Long.class).optional())
        .isEmpty();
    assertThat(audits("CANDIDATE_REJECTED", id)).isOne();
    send(post(API + "/" + id + "/reject"), "", APPROVE).andExpect(status().isConflict());
    send(post(API + "/" + id + "/approve"), "{\"draftVersionId\":" + draft + "}", APPROVE).andExpect(status().isConflict());
    send(post(API + "/999999/reject"), "", APPROVE).andExpect(status().isNotFound());
    send(post(API + "/999999/approve"), "{\"draftVersionId\":" + draft + "}", APPROVE).andExpect(status().isNotFound());
    assertThat(taxonomy.tree(draft).model().competencies()).hasSize(1);
  }

  @Test
  void listFiltersByStatusNewestFirst() throws Exception {
    long first = propose("JAVA", "A1");
    long second = propose("JAVA", "A2");
    send(post(API + "/" + first + "/reject"), "", APPROVE).andExpect(status().isNoContent());
    send(get(API), "", APPROVE).andExpect(jsonPath("$.length()").value(2)).andExpect(jsonPath("$[0].id").value(second))
        .andExpect(jsonPath("$[1].id").value(first));
    send(get(API + "?status=PROPOSED"), "", MANAGE).andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].id").value(second));
    send(get(API + "?status=REJECTED"), "", MANAGE).andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].id").value(first)).andExpect(jsonPath("$[0].decidedBy").value("admin"));
    send(get(API + "?status=APPROVED"), "", MANAGE).andExpect(jsonPath("$.length()").value(0));
    send(get(API + "?status=BOGUS"), "", MANAGE).andExpect(status().isBadRequest());
  }

  @Test
  void proposalsAreValidated() throws Exception {
    for (String body : List.of(proposal("java", "X"), proposal("JAVA", "x y"), proposal("", "X"),
        "{\"technologyCode\":\"JAVA\",\"code\":\"X\",\"name\":\" \",\"evidenceCount\":1}",
        "{\"technologyCode\":\"JAVA\",\"code\":\"X\",\"name\":\"n\",\"evidenceCount\":-1}",
        "{\"technologyCode\":\"JAVA\",\"code\":\"X\",\"name\":\"n\"}",
        "{\"technologyCode\":\"JAVA\",\"code\":\"X\",\"name\":\"" + "n".repeat(201) + "\",\"evidenceCount\":1}",
        "{\"technologyCode\":\"JAVA\",\"code\":\"X\",\"name\":\"n\",\"rationale\":\"" + "r".repeat(1001) + "\",\"evidenceCount\":1}")) {
      send(post(API), body, MANAGE).andExpect(status().isBadRequest());
    }
    send(post(API), "{\"technologyCode\":\"JAVA\",\"code\":\"X\",\"name\":\"n\",\"evidenceCount\":0}", MANAGE)
        .andExpect(status().isCreated());
    assertThat(jdbc.sql("SELECT COUNT(*) FROM skill_candidate").query(Long.class).single()).isOne();
  }

  @Test
  void proposingNeedsManageAndDecidingNeedsApprove() throws Exception {
    long id = propose("JAVA", "X");
    long draft = draft();
    send(post(API), proposal("JAVA", "Y"), APPROVE).andExpect(status().isForbidden());
    send(post(API), proposal("JAVA", "Y"), "VIEW_ASSESSMENTS").andExpect(status().isForbidden());
    send(get(API), "", "VIEW_ASSESSMENTS").andExpect(status().isForbidden());
    send(get(API), "", APPROVE).andExpect(status().isOk());
    for (String p : List.of(MANAGE, "VIEW_ASSESSMENTS")) {
      send(post(API + "/" + id + "/approve"), "{\"draftVersionId\":" + draft + "}", p).andExpect(status().isForbidden());
      send(post(API + "/" + id + "/reject"), "", p).andExpect(status().isForbidden());
    }
    assertThat(statusOf(id)).isEqualTo("PROPOSED");
    assertThat(jdbc.sql("SELECT COUNT(*) FROM skill_candidate").query(Long.class).single()).isOne();
  }
}
