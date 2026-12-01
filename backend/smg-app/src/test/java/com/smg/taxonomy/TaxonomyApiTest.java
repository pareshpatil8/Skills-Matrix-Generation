package com.smg.taxonomy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.smg.taxonomy.Taxonomy.Comp;
import com.smg.taxonomy.Taxonomy.Ind;
import com.smg.taxonomy.Taxonomy.Model;
import com.smg.taxonomy.Taxonomy.Status;
import com.smg.taxonomy.Taxonomy.Target;
import com.smg.taxonomy.Taxonomy.Tech;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.server.ResponseStatusException;

/** T20 boundary: lifecycle, immutability, CRUD, import/export, candidates, RBAC and audit over HTTP. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TaxonomyApiTest {
  static final String API = "/api/v1/taxonomy";
  static final String MANAGE = "MANAGE_TAXONOMY";
  static final String APPROVE = "APPROVE_METHODOLOGY";
  static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
  static final AtomicInteger SEQ = new AtomicInteger();
  static final Model SAMPLE = new Model(List.of(new Tech("JAVA", "Java")), List.of(new Comp("JAVA", "SPRING", "Spring")),
      List.of(new Ind("SPRING", "API", "API contracts", null), new Ind("SPRING", "DI", "Dependency injection", "Observable")),
      List.of(new Target("SENIOR", "SPRING", 7)));
  static final Model EMPTY = new Model(List.of(), List.of(), List.of(), List.of());

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired TaxonomyService taxonomy;
  @Autowired org.springframework.core.env.Environment env;

  @BeforeEach
  void wipe() {
    for (String t : List.of("methodology_version", "role_target", "competency_indicator", "skill_candidate", "competency",
        "technology", "taxonomy_version")) {
      jdbc.sql("DELETE FROM " + t).update();
    }
  }

  static <B extends AbstractMockHttpServletRequestBuilder<B>> B auth(B b, String... permissions) {
    return b.with(user("admin").authorities(java.util.Arrays.stream(permissions)
        .map(p -> (org.springframework.security.core.GrantedAuthority) () -> p).toList()))
        .cookie(new Cookie("XSRF-TOKEN", "t")).header("X-XSRF-TOKEN", "t");
  }

  ResultActions as(MockHttpServletRequestBuilder b, String... permissions) throws Exception {
    return mvc.perform(auth(b, permissions).contentType(MediaType.APPLICATION_JSON));
  }

  ResultActions call(MockHttpServletRequestBuilder b, String json, String... permissions) throws Exception {
    return mvc.perform(auth(b, permissions).contentType(MediaType.APPLICATION_JSON).content(json));
  }

  static String n(String prefix) {
    return prefix + SEQ.incrementAndGet();
  }

  long draft(Model m) {
    return taxonomy.createDraft(n("tax"), m, "TEST", null, "author");
  }

  long active() {
    long id = draft(SAMPLE);
    taxonomy.activate(id, "admin");
    return id;
  }

  long count(String table) {
    return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
  }

  long audits(String action, Object target) {
    return jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = ? AND target_id = ? AND category = 'CONFIG' "
        + "AND actor_name = 'admin' AND outcome = 'SUCCESS'").params(action, String.valueOf(target)).query(Long.class).single();
  }

  static long idOf(ResultActions r) {
    String loc = r.andReturn().getResponse().getHeader("Location");
    return Long.parseLong(loc.substring(loc.lastIndexOf('/') + 1));
  }

  Model model(long id) {
    return taxonomy.tree(id).model();
  }

  // ---- lifecycle -----------------------------------------------------------------------------------------------

  @Test
  void activationRecordsApproverRetiresThePreviousAndLeavesExactlyOneActive() throws Exception {
    long a = draft(SAMPLE);
    long b = draft(SAMPLE);
    as(get(API + "/active"), MANAGE).andExpect(status().isNotFound());
    as(post(API + "/versions/" + a + "/activate"), APPROVE).andExpect(status().isNoContent());
    Taxonomy.Version v = taxonomy.version(a);
    assertThat(v.status()).isEqualTo(Status.ACTIVE);
    assertThat(v.approvedBy()).isEqualTo("admin");
    assertThat(v.activatedAt()).isNotNull();
    assertThat(v.experimental()).isFalse();
    as(get(API + "/active"), "VIEW_ASSESSMENTS").andExpect(status().isOk())
        .andExpect(jsonPath("$.version.id").value(a)).andExpect(jsonPath("$.model.technologies[0].code").value("JAVA"));

    as(post(API + "/versions/" + b + "/activate"), APPROVE).andExpect(status().isNoContent());
    assertThat(taxonomy.version(a).status()).isEqualTo(Status.RETIRED);
    assertThat(taxonomy.version(b).status()).isEqualTo(Status.ACTIVE);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM taxonomy_version WHERE status = 'ACTIVE'").query(Long.class).single()).isOne();
    assertThat(taxonomy.active().version().id()).isEqualTo(b);

    as(post(API + "/versions/" + a + "/activate"), APPROVE).andExpect(status().isConflict());
    as(post(API + "/versions/" + b + "/activate"), APPROVE).andExpect(status().isConflict());
    as(post(API + "/versions/999999/activate"), APPROVE).andExpect(status().isNotFound());
    assertThat(audits("TAXONOMY_ACTIVATED", a)).isOne();
    assertThat(audits("TAXONOMY_ACTIVATED", b)).isOne();
  }

  /** R5 #2: four-eyes; the creator (import or clone) cannot activate, the refusal is audited and changes nothing. */
  @Test
  void theCreatorCannotActivateTheirOwnDraft() throws Exception {
    long id = idOf(upload("Mine", export(draft(SAMPLE)), MANAGE).andExpect(status().isCreated()));
    as(post(API + "/versions/" + id + "/activate"), APPROVE).andExpect(status().isForbidden());
    assertThat(taxonomy.version(id).status()).isEqualTo(Status.DRAFT);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'TAXONOMY_ACTIVATED' AND target_id = ? "
        + "AND actor_name = 'admin' AND outcome = 'DENIED'").param(String.valueOf(id)).query(Long.class).single()).isOne();
  }

  @Test
  void aTaxonomyWithoutIndicatorsCannotBeActivated() throws Exception {
    long empty = draft(EMPTY);
    long noIndicators = draft(new Model(SAMPLE.technologies(), SAMPLE.competencies(), List.of(), List.of()));
    for (long id : new long[] {empty, noIndicators}) {
      as(post(API + "/versions/" + id + "/activate"), APPROVE).andExpect(status().isConflict());
      assertThat(taxonomy.version(id).status()).isEqualTo(Status.DRAFT);
    }
    assertThat(audits("TAXONOMY_ACTIVATED", empty)).isZero();
  }

  @Test
  void versionsAndTreesAreReadable() throws Exception {
    long a = active();
    long b = draft(SAMPLE);
    as(get(API + "/versions"), MANAGE).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
        .andExpect(jsonPath("$[0].id").value(a)).andExpect(jsonPath("$[0].status").value("ACTIVE"))
        .andExpect(jsonPath("$[1].status").value("DRAFT"));
    as(get(API + "/versions/" + b), APPROVE).andExpect(status().isOk()).andExpect(jsonPath("$.version.name").exists())
        .andExpect(jsonPath("$.model.competencies[0].technologyCode").value("JAVA"))
        .andExpect(jsonPath("$.model.indicators.length()").value(2))
        .andExpect(jsonPath("$.model.roleTargets[0].targetLevel").value(7));
    as(get(API + "/versions/999999"), MANAGE).andExpect(status().isNotFound());
  }

  // ---- immutability --------------------------------------------------------------------------------------------

  List<MockHttpServletRequestBuilder> edits(long v) {
    String b = API + "/versions/" + v;
    return List.of(post(b + "/technologies"), put(b + "/technologies/JAVA"), delete(b + "/technologies/JAVA"),
        post(b + "/competencies"), put(b + "/competencies/SPRING"), delete(b + "/competencies/SPRING"),
        post(b + "/indicators"), put(b + "/indicators/SPRING/DI"), delete(b + "/indicators/SPRING/DI"),
        put(b + "/role-targets"), delete(b + "/role-targets/SENIOR/SPRING"));
  }

  static final List<String> BODIES = List.of("{\"code\":\"NEW\",\"name\":\"n\"}", "{\"name\":\"n\"}", "",
      "{\"technologyCode\":\"JAVA\",\"code\":\"NEW\",\"name\":\"n\"}", "{\"name\":\"n\"}", "",
      "{\"competencyCode\":\"SPRING\",\"code\":\"NEW\",\"name\":\"n\"}", "{\"name\":\"n\"}", "",
      "{\"roleCode\":\"SENIOR\",\"competencyCode\":\"SPRING\",\"targetLevel\":1}", "");

  @Test
  void activeVersionRejectsDeletingChildlessNodes() throws Exception {
    Model m = new Model(List.of(new Tech("JAVA", "Java"), new Tech("LONE", "Lone")),
        List.of(new Comp("JAVA", "BARE", "Bare"), new Comp("JAVA", "SPRING", "Spring")), SAMPLE.indicators(),
        SAMPLE.roleTargets());
    long v = draft(m);
    taxonomy.activate(v, "admin");
    String b = API + "/versions/" + v;
    as(delete(b + "/competencies/BARE"), MANAGE).andExpect(status().isConflict());
    as(delete(b + "/technologies/LONE"), MANAGE).andExpect(status().isConflict());
    assertThat(model(v)).isEqualTo(m);
  }

  @Test
  void activeAndRetiredVersionsRejectEveryEdit() throws Exception {
    long retired = active();
    long active = active();
    long before = count("audit_event");
    for (long v : new long[] {active, retired}) {
      List<MockHttpServletRequestBuilder> requests = edits(v);
      for (int i = 0; i < requests.size(); i++) {
        call(requests.get(i), BODIES.get(i), MANAGE).andExpect(status().isConflict());
      }
      assertThat(model(v)).isEqualTo(SAMPLE);
    }
    assertThat(count("audit_event")).isEqualTo(before);
    assertThat(taxonomy.version(retired).status()).isEqualTo(Status.RETIRED);
  }

  @Test
  void editsOfAnUnknownVersionAreNotFound() throws Exception {
    List<MockHttpServletRequestBuilder> requests = edits(999999);
    for (int i = 0; i < requests.size(); i++) {
      call(requests.get(i), BODIES.get(i), MANAGE).andExpect(status().isNotFound());
    }
  }

  // ---- clone ---------------------------------------------------------------------------------------------------

  @Test
  void cloneOfTheActiveVersionIsAnEditableDraftAndTheActiveOneStaysUntouched() throws Exception {
    call(post(API + "/versions/clone"), "{\"name\":\"nothing\"}", MANAGE).andExpect(status().isConflict());
    long active = active();
    long clone = idOf(call(post(API + "/versions/clone"), "{\"name\":\"  Next release  \"}", MANAGE)
        .andExpect(status().isCreated()));
    Taxonomy.Version v = taxonomy.version(clone);
    assertThat(v.status()).isEqualTo(Status.DRAFT);
    assertThat(v.name()).isEqualTo("Next release");
    assertThat(model(clone)).isEqualTo(SAMPLE);
    assertThat(audits("TAXONOMY_CLONED", clone)).isOne();
    assertThat(jdbc.sql("SELECT reason FROM audit_event WHERE action = 'TAXONOMY_CLONED' AND target_id = ?")
        .param(String.valueOf(clone)).query(String.class).single()).isEqualTo("from " + active);

    call(post(API + "/versions/" + clone + "/technologies"), "{\"code\":\"ORACLE\",\"name\":\"Oracle\"}", MANAGE)
        .andExpect(status().isCreated());
    assertThat(model(clone).technologies()).hasSize(2);
    assertThat(model(active)).isEqualTo(SAMPLE);
  }

  @Test
  void cloneNeedsAUniqueNameOfAtMost100Characters() throws Exception {
    long active = active();
    String name = taxonomy.version(active).name();
    call(post(API + "/versions/clone"), "{\"name\":\"" + name + "\"}", MANAGE).andExpect(status().isConflict());
    call(post(API + "/versions/clone"), "{\"name\":\"" + "x".repeat(101) + "\"}", MANAGE).andExpect(status().isBadRequest());
    call(post(API + "/versions/clone"), "{\"name\":\"" + "x".repeat(100) + "\"}", MANAGE).andExpect(status().isCreated());
    call(post(API + "/versions/clone"), "{\"name\":\" \"}", MANAGE).andExpect(status().isBadRequest());
    call(post(API + "/versions/clone"), "{}", MANAGE).andExpect(status().isBadRequest());
    assertThat(count("taxonomy_version")).isEqualTo(2);
  }

  // ---- DRAFT CRUD ----------------------------------------------------------------------------------------------

  @Test
  void technologiesCompetenciesIndicatorsAndTargetsAreMaintainedOnADraftAndAudited() throws Exception {
    long v = draft(EMPTY);
    String b = API + "/versions/" + v;
    call(post(b + "/technologies"), "{\"code\":\"JAVA\",\"name\":\"Java\"}", MANAGE).andExpect(status().isCreated())
        .andExpect(header().string("Location", b + "/technologies/JAVA"));
    call(put(b + "/technologies/JAVA"), "{\"name\":\"Java 21\"}", MANAGE).andExpect(status().isNoContent());
    call(post(b + "/competencies"), "{\"technologyCode\":\"JAVA\",\"code\":\"SPRING\",\"name\":\"Spring\"}", MANAGE)
        .andExpect(status().isCreated()).andExpect(header().string("Location", b + "/competencies/SPRING"));
    call(put(b + "/competencies/SPRING"), "{\"name\":\"Spring Boot\"}", MANAGE).andExpect(status().isNoContent());
    call(post(b + "/indicators"), "{\"competencyCode\":\"SPRING\",\"code\":\"DI\",\"name\":\"DI\",\"description\":\"d\"}",
        MANAGE).andExpect(status().isCreated()).andExpect(header().string("Location", b + "/indicators/SPRING/DI"));
    call(put(b + "/indicators/SPRING/DI"), "{\"name\":\"Dependency injection\",\"description\":\"evidence\"}", MANAGE)
        .andExpect(status().isNoContent());
    call(put(b + "/role-targets"), "{\"roleCode\":\"SENIOR\",\"competencyCode\":\"SPRING\",\"targetLevel\":3}", MANAGE)
        .andExpect(status().isNoContent());
    call(put(b + "/role-targets"), "{\"roleCode\":\"SENIOR\",\"competencyCode\":\"SPRING\",\"targetLevel\":8}", MANAGE)
        .andExpect(status().isNoContent());
    assertThat(model(v)).isEqualTo(new Model(List.of(new Tech("JAVA", "Java 21")),
        List.of(new Comp("JAVA", "SPRING", "Spring Boot")),
        List.of(new Ind("SPRING", "DI", "Dependency injection", "evidence")),
        List.of(new Target("SENIOR", "SPRING", 8))));
    assertThat(count("role_target")).isOne();

    call(put(b + "/indicators/SPRING/DI"), "{\"name\":\"DI\"}", MANAGE).andExpect(status().isNoContent());
    assertThat(model(v).indicators().get(0).description()).isNull();

    as(delete(b + "/role-targets/SENIOR/SPRING"), MANAGE).andExpect(status().isNoContent());
    as(delete(b + "/indicators/SPRING/DI"), MANAGE).andExpect(status().isNoContent());
    as(delete(b + "/competencies/SPRING"), MANAGE).andExpect(status().isNoContent());
    as(delete(b + "/technologies/JAVA"), MANAGE).andExpect(status().isNoContent());
    assertThat(model(v)).isEqualTo(EMPTY);

    for (String action : List.of("TECHNOLOGY_CREATED", "TECHNOLOGY_UPDATED", "TECHNOLOGY_DELETED", "COMPETENCY_CREATED",
        "COMPETENCY_UPDATED", "COMPETENCY_DELETED", "INDICATOR_CREATED", "INDICATOR_DELETED",
        "ROLE_TARGET_DELETED")) {
      assertThat(audits(action, v)).as(action).isOne();
    }
    assertThat(audits("INDICATOR_UPDATED", v)).isEqualTo(2);
    assertThat(audits("ROLE_TARGET_SET", v)).isEqualTo(2);
    assertThat(jdbc.sql("SELECT reason FROM audit_event WHERE action = 'ROLE_TARGET_SET' AND target_id = ? ORDER BY id")
        .param(String.valueOf(v)).query(String.class).list()).containsExactly("SENIOR/SPRING=3", "SENIOR/SPRING=8");
    assertThat(jdbc.sql("SELECT reason FROM audit_event WHERE action = 'INDICATOR_CREATED' AND target_id = ?")
        .param(String.valueOf(v)).query(String.class).single()).isEqualTo("SPRING/DI");
  }

  @Test
  void invalidEditsAreRejectedAndNeitherChangeNorAuditAnything() throws Exception {
    long v = draft(SAMPLE);
    String b = API + "/versions/" + v;
    long audits = count("audit_event");
    String lvl = "{\"roleCode\":\"SENIOR\",\"competencyCode\":\"SPRING\",\"targetLevel\":";
    // 400: bean validation and unknown parents
    for (String[] r : new String[][] {
        {"POST", "/technologies", "{\"code\":\"low\",\"name\":\"n\"}"}, {"POST", "/technologies", "{\"code\":\"X\",\"name\":\" \"}"},
        {"POST", "/technologies", "{\"code\":\"X\",\"name\":\"" + "n".repeat(201) + "\"}"},
        {"POST", "/technologies", "{\"code\":\"" + "X".repeat(65) + "\",\"name\":\"n\"}"},
        {"PUT", "/technologies/JAVA", "{\"name\":\"\"}"}, {"PUT", "/competencies/SPRING", "{}"},
        {"POST", "/competencies", "{\"technologyCode\":\"JAVA\",\"code\":\"x\",\"name\":\"n\"}"},
        {"POST", "/competencies", "{\"technologyCode\":\"NOPE\",\"code\":\"NEW\",\"name\":\"n\"}"},
        {"POST", "/indicators", "{\"competencyCode\":\"NOPE\",\"code\":\"NEW\",\"name\":\"n\"}"},
        {"POST", "/indicators", "{\"competencyCode\":\"SPRING\",\"code\":\"NEW\",\"name\":\"n\",\"description\":\"" + "d".repeat(1001) + "\"}"},
        {"PUT", "/indicators/SPRING/DI", "{\"name\":\"n\",\"description\":\"" + "d".repeat(1001) + "\"}"},
        {"PUT", "/role-targets", lvl + "11}"}, {"PUT", "/role-targets", lvl + "-1}"},
        {"PUT", "/role-targets", "{\"roleCode\":\"SENIOR\",\"competencyCode\":\"SPRING\"}"},
        {"PUT", "/role-targets", "{\"roleCode\":\"r\",\"competencyCode\":\"SPRING\",\"targetLevel\":1}"},
        {"PUT", "/role-targets", "{\"roleCode\":\"SENIOR\",\"competencyCode\":\"NOPE\",\"targetLevel\":1}"}}) {
      MockHttpServletRequestBuilder req = r[0].equals("POST") ? post(b + r[1]) : put(b + r[1]);
      call(req, r[2], MANAGE).andExpect(status().isBadRequest());
    }
    // 409: duplicates and nodes that still have children
    call(post(b + "/technologies"), "{\"code\":\"JAVA\",\"name\":\"again\"}", MANAGE).andExpect(status().isConflict());
    call(post(b + "/competencies"), "{\"technologyCode\":\"JAVA\",\"code\":\"SPRING\",\"name\":\"again\"}", MANAGE)
        .andExpect(status().isConflict());
    call(post(b + "/indicators"), "{\"competencyCode\":\"SPRING\",\"code\":\"DI\",\"name\":\"again\"}", MANAGE)
        .andExpect(status().isConflict());
    as(delete(b + "/technologies/JAVA"), MANAGE).andExpect(status().isConflict());
    as(delete(b + "/competencies/SPRING"), MANAGE).andExpect(status().isConflict());
    // 404: unknown nodes
    call(put(b + "/technologies/NOPE"), "{\"name\":\"n\"}", MANAGE).andExpect(status().isNotFound());
    as(delete(b + "/technologies/NOPE"), MANAGE).andExpect(status().isNotFound());
    call(put(b + "/competencies/NOPE"), "{\"name\":\"n\"}", MANAGE).andExpect(status().isNotFound());
    as(delete(b + "/competencies/NOPE"), MANAGE).andExpect(status().isNotFound());
    call(put(b + "/indicators/SPRING/NOPE"), "{\"name\":\"n\"}", MANAGE).andExpect(status().isNotFound());
    call(put(b + "/indicators/NOPE/DI"), "{\"name\":\"n\"}", MANAGE).andExpect(status().isNotFound());
    as(delete(b + "/indicators/SPRING/NOPE"), MANAGE).andExpect(status().isNotFound());
    as(delete(b + "/indicators/NOPE/DI"), MANAGE).andExpect(status().isNotFound());
    as(delete(b + "/role-targets/SENIOR/NOPE"), MANAGE).andExpect(status().isNotFound());
    as(delete(b + "/role-targets/GHOST/SPRING"), MANAGE).andExpect(status().isNotFound());

    assertThat(model(v)).isEqualTo(SAMPLE);
    assertThat(count("audit_event")).isEqualTo(audits);
  }

  // ---- permissions ---------------------------------------------------------------------------------------------

  @Test
  void permissionsSeparateReadingEditingAndApproving() throws Exception {
    long v = draft(SAMPLE);
    List<MockHttpServletRequestBuilder> reads = List.of(get(API + "/versions"), get(API + "/versions/" + v),
        get(API + "/versions/" + v + "/export"));
    for (MockHttpServletRequestBuilder read : reads) {
      for (String p : List.of(MANAGE, APPROVE, "VIEW_ASSESSMENTS")) {
        as(read, p).andExpect(status().isOk());
      }
      as(read, "MANAGE_SOURCES").andExpect(status().isForbidden());
      as(read).andExpect(status().isForbidden());
    }
    mvc.perform(get(API + "/versions")).andExpect(status().is4xxClientError());

    for (String p : List.of(APPROVE, "VIEW_ASSESSMENTS")) { // everything that changes a draft needs MANAGE_TAXONOMY
      List<MockHttpServletRequestBuilder> requests = new ArrayList<>(edits(v));
      requests.add(post(API + "/versions/clone"));
      for (int i = 0; i < requests.size(); i++) {
        call(requests.get(i), i < BODIES.size() ? BODIES.get(i) : "{\"name\":\"c\"}", p).andExpect(status().isForbidden());
      }
      mvc.perform(auth(multipart(API + "/versions/import").file(new MockMultipartFile("file", "t.xlsx", XLSX, new byte[1]))
          .param("name", "x"), p)).andExpect(status().isForbidden());
    }
    as(post(API + "/versions/" + v + "/activate"), MANAGE).andExpect(status().isForbidden());
    as(post(API + "/versions/" + v + "/activate"), "VIEW_ASSESSMENTS").andExpect(status().isForbidden());
    assertThat(taxonomy.version(v).status()).isEqualTo(Status.DRAFT);
    assertThat(model(v)).isEqualTo(SAMPLE);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'TAXONOMY_EXPORTED' AND target_id = ?")
        .param(String.valueOf(v)).query(Long.class).single()).isEqualTo(3);
  }

  // ---- import and export ---------------------------------------------------------------------------------------

  byte[] export(long v) throws Exception {
    return as(get(API + "/versions/" + v + "/export"), MANAGE).andExpect(status().isOk())
        .andReturn().getResponse().getContentAsByteArray();
  }

  ResultActions upload(String name, byte[] bytes, String... permissions) throws Exception {
    return mvc.perform(auth(multipart(API + "/versions/import").file(new MockMultipartFile("file", "t.xlsx", XLSX, bytes))
        .param("name", name), permissions));
  }

  @Test
  void exportThenImportCreatesAnIdenticalDraftAndBothAreAudited() throws Exception {
    long v = active();
    as(get(API + "/versions/" + v + "/export"), MANAGE).andExpect(status().isOk())
        .andExpect(header().string("Content-Type", XLSX))
        .andExpect(header().string("Content-Disposition", "attachment; filename=\"taxonomy-" + v + ".xlsx\""));
    byte[] bytes = export(v);
    long copy = idOf(upload("Imported", bytes, MANAGE).andExpect(status().isCreated()));
    Taxonomy.Version imported = taxonomy.version(copy);
    assertThat(imported.status()).isEqualTo(Status.DRAFT);
    assertThat(imported.name()).isEqualTo("Imported");
    assertThat(model(copy)).isEqualTo(SAMPLE);
    assertThat(audits("TAXONOMY_IMPORTED", copy)).isOne();
    assertThat(taxonomy.version(v).status()).isEqualTo(Status.ACTIVE);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'TAXONOMY_EXPORTED' AND target_id = ? "
        + "AND category = 'EXPORT' AND actor_name = 'admin' AND outcome = 'SUCCESS'").param(String.valueOf(v))
        .query(Long.class).single()).isEqualTo(2);
    as(get(API + "/versions/999999/export"), MANAGE).andExpect(status().isNotFound());
  }

  /** R5 #4: explicit upload limits (Spring's implicit 1 MB default is not relied on); larger uploads get 413. */
  @Test
  void uploadsAreLimitedToFiveMegabytes() {
    assertThat(env.getProperty("spring.servlet.multipart.max-file-size")).isEqualTo("5MB");
    assertThat(env.getProperty("spring.servlet.multipart.max-request-size")).isEqualTo("5MB");
  }

  @Test
  void importNeedsAValidUniqueNameAndAFile() throws Exception {
    byte[] bytes = export(draft(SAMPLE));
    long versions = count("taxonomy_version");
    upload("x".repeat(101), bytes, MANAGE).andExpect(status().isBadRequest());
    upload(" ", bytes, MANAGE).andExpect(status().isBadRequest());
    long id = idOf(upload("Once", bytes, MANAGE).andExpect(status().isCreated()));
    upload("Once", bytes, MANAGE).andExpect(status().isConflict());
    assertThat(count("taxonomy_version")).isEqualTo(versions + 1);
    mvc.perform(auth(multipart(API + "/versions/import").param("name", "nofile"), MANAGE)).andExpect(status().isBadRequest());
    assertThat(model(id)).isEqualTo(SAMPLE);
  }

  @Test
  void aRejectedImportReportsEveryRowErrorChangesNothingAndIsAudited() throws Exception {
    byte[] bad = TaxonomyExcelTest.book(TaxonomyExcelTest.rows(new Object[] {"OKAY", "fine"}, new Object[] {"OKAY", "dup"}),
        TaxonomyExcelTest.COMP, TaxonomyExcelTest.IND, TaxonomyExcelTest.rows(new Object[] {"R", "SPRING", 11}));
    long versions = count("taxonomy_version");
    long technologies = count("technology");
    String rejected = "SELECT COUNT(*) FROM audit_event WHERE action = 'TAXONOMY_IMPORT_REJECTED' AND target_id = 'Bad'";
    long rejectedBefore = jdbc.sql(rejected).query(Long.class).single();
    upload("Bad", bad, MANAGE).andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.errorCount").value(3))
        .andExpect(jsonPath("$.errors.length()").value(3))
        .andExpect(jsonPath("$.errors[0].sheet").value("Technologies")).andExpect(jsonPath("$.errors[0].row").value(3))
        .andExpect(jsonPath("$.errors[0].column").value("code")).andExpect(jsonPath("$.errors[0].kind").value("DUPLICATE"))
        .andExpect(jsonPath("$.errors[1].kind").value("UNKNOWN_PARENT"))
        .andExpect(jsonPath("$.errors[2].kind").value("INVALID_LEVEL"));
    assertThat(count("taxonomy_version")).isEqualTo(versions);
    assertThat(count("technology")).isEqualTo(technologies);
    assertThat(jdbc.sql(rejected).query(Long.class).single()).isEqualTo(rejectedBefore + 1);
    assertThat(jdbc.sql("SELECT reason FROM audit_event WHERE action = 'TAXONOMY_IMPORT_REJECTED' AND target_id = 'Bad' "
        + "AND category = 'CONFIG' AND outcome = 'FAILURE' AND actor_name = 'admin' ORDER BY id DESC FETCH FIRST 1 ROWS ONLY")
        .query(String.class).single()).isEqualTo("3 row errors");
    upload("Garbage", "not a workbook".getBytes(), MANAGE).andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.errors[0].kind").value("UNREADABLE_FILE"));
    assertThat(count("taxonomy_version")).isEqualTo(versions);
  }

  @Test
  void aRejectedImportOfAnActiveTaxonomysWorkbookLeavesApprovedDataUntouched() throws Exception {
    long active = active();
    byte[] bad = TaxonomyExcelTest.book(TaxonomyExcelTest.TECH, TaxonomyExcelTest.COMP, TaxonomyExcelTest.IND,
        TaxonomyExcelTest.rows(new Object[] {"R", "SPRING", "=1+1"}));
    upload("Bad2", bad, MANAGE).andExpect(status().isUnprocessableEntity());
    assertThat(model(active)).isEqualTo(SAMPLE);
    assertThat(taxonomy.version(active).status()).isEqualTo(Status.ACTIVE);
  }

  @Test
  void onlyTheFirst200ErrorsAreListedButAllAreCounted() throws Exception {
    Object[][] rows = new Object[250][];
    for (int i = 0; i < rows.length; i++) {
      rows[i] = new Object[] {"bad", "n"};
    }
    byte[] bad = TaxonomyExcelTest.book(TaxonomyExcelTest.rows(rows), List.of(), List.of(), List.of());
    upload("Many", bad, MANAGE).andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.errorCount").value(250))
        .andExpect(jsonPath("$.errors.length()").value(200));
  }

  @Test
  void importedFormulaLookingCellsNeverReachTheDatabase() throws Exception {
    byte[] bad = TaxonomyExcelTest.book(TaxonomyExcelTest.rows(new Object[] {"JAVA", "=HYPERLINK(\"http://evil\")"}),
        List.of(), List.of(), List.of());
    upload("Inject", bad, MANAGE).andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.errors[0].kind").value("FORMULA_INJECTION"));
    assertThat(jdbc.sql("SELECT COUNT(*) FROM technology WHERE name LIKE '=%'").query(Long.class).single()).isZero();
  }

  @Test
  void namesThatLookLikeFormulasAreEscapedOnExportAndSurviveAReimport() throws Exception {
    long v = draft(EMPTY);
    call(post(API + "/versions/" + v + "/technologies"), "{\"code\":\"JAVA\",\"name\":\"=1+1\"}", MANAGE)
        .andExpect(status().isCreated());
    byte[] bytes = export(v);
    long copy = idOf(upload("Escaped", bytes, MANAGE).andExpect(status().isCreated()));
    assertThat(model(copy).technologies().get(0).name()).isEqualTo("'=1+1"); // inert text now
    byte[] again = export(copy);
    assertThat(model(idOf(upload("Escaped again", again, MANAGE).andExpect(status().isCreated()))).technologies().get(0).name())
        .isEqualTo("'=1+1");
  }

  // ---- cache and concurrency -----------------------------------------------------------------------------------

  @Test
  void activeContentIsServedFromTheCacheButDraftsAreAlwaysRead() {
    long a = active();
    Model cached = taxonomy.tree(a).model();
    jdbc.sql("UPDATE technology SET name = 'tampered' WHERE taxonomy_version_id = ?").param(a).update();
    assertThat(taxonomy.tree(a).model()).isEqualTo(cached);
    assertThat(taxonomy.active().model()).isEqualTo(cached);

    long d = draft(SAMPLE);
    assertThat(model(d).technologies().get(0).name()).isEqualTo("Java");
    jdbc.sql("UPDATE technology SET name = 'edited' WHERE taxonomy_version_id = ?").param(d).update();
    assertThat(model(d).technologies().get(0).name()).isEqualTo("edited");

    taxonomy.activate(d, "admin"); // the version row is never cached, so retirement shows at once
    assertThat(taxonomy.tree(a).version().status()).isEqualTo(Status.RETIRED);
    assertThat(taxonomy.tree(a).model()).isEqualTo(cached);
  }

  @Test
  void concurrentActivationsOfDifferentDraftsLeaveExactlyOneActive() throws Exception {
    List<Long> ids = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      ids.add(draft(SAMPLE));
    }
    List<Object> outcomes = race(ids.stream().map(id -> (Callable<Object>) () -> {
      taxonomy.activate(id, "admin");
      return "ok";
    }).toList());
    assertThat(outcomes).containsOnly("ok");
    assertThat(jdbc.sql("SELECT COUNT(*) FROM taxonomy_version WHERE status = 'ACTIVE'").query(Long.class).single()).isOne();
    assertThat(jdbc.sql("SELECT COUNT(*) FROM taxonomy_version WHERE status = 'RETIRED'").query(Long.class).single()).isEqualTo(4);
    assertThat(ids).contains(taxonomy.active().version().id());
  }

  @Test
  void concurrentActivationOfTheSameDraftSucceedsOnceAndConflictsOnce() throws Exception {
    long id = draft(SAMPLE);
    List<Object> outcomes = race(List.of(() -> {
      taxonomy.activate(id, "admin");
      return "ok";
    }, () -> {
      taxonomy.activate(id, "admin");
      return "ok";
    }));
    assertThat(outcomes).filteredOn("ok"::equals).hasSize(1);
    assertThat(outcomes).filteredOn(ResponseStatusException.class::isInstance).hasSize(1)
        .allSatisfy(e -> assertThat(((ResponseStatusException) e).getStatusCode().value()).isEqualTo(409));
    assertThat(audits("TAXONOMY_ACTIVATED", id)).isOne();
  }

  @Test
  void anEditRacingAnActivationEitherLandsInTheVersionBeforeItIsFrozenOrIsRefused() throws Exception {
    long id = draft(SAMPLE);
    List<Object> outcomes = race(List.of(() -> {
      taxonomy.activate(id, "admin");
      return "activated";
    }, () -> {
      try {
        taxonomy.addTechnology(id, new Tech("LATE", "Late"), "admin");
        return "added";
      } catch (ResponseStatusException e) {
        return e;
      }
    }));
    assertThat(outcomes).contains("activated");
    boolean added = outcomes.contains("added");
    assertThat(model(id).technologies()).hasSize(added ? 2 : 1);
    assertThat(audits("TECHNOLOGY_CREATED", id)).isEqualTo(added ? 1 : 0);
  }

  /** Runs all tasks at the same instant; returns each result or the exception it threw. */
  static List<Object> race(List<Callable<Object>> tasks) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
    try {
      CountDownLatch go = new CountDownLatch(1);
      List<Future<Object>> futures = tasks.stream().map(t -> pool.submit(() -> {
        go.await();
        try {
          return t.call();
        } catch (Exception e) {
          return e;
        }
      })).toList();
      go.countDown();
      List<Object> out = new ArrayList<>();
      for (Future<Object> f : futures) {
        out.add(f.get());
      }
      return out;
    } finally {
      pool.shutdownNow();
    }
  }
}
