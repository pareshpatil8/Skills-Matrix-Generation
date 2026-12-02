package com.smg.audit;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Category.SECURITY;
import static com.smg.audit.AuditService.Outcome.DENIED;
import static com.smg.audit.AuditService.Outcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuditTest {
  @Autowired MockMvc mvc;
  @Autowired AuditService audit;

  static AuditService.Filter actor(String actor) {
    return new AuditService.Filter(null, null, null, actor, null, null);
  }

  /** PR-F038 / DEC-006, moved from T03: the service and everything compiled into the app expose no update/delete path. */
  @Test
  void auditIsAppendOnly() throws IOException {
    List<String> api = Arrays.stream(AuditService.class.getDeclaredMethods())
        .filter(m -> Modifier.isPublic(m.getModifiers())).map(Method::getName).sorted().toList();
    assertThat(api).containsExactly("query", "record");
    Pattern mutation = Pattern.compile("(?i)(UPDATE|DELETE\\s+FROM|TRUNCATE\\s+TABLE|MERGE\\s+INTO)\\s+audit_event");
    Path classes = Path.of(AuditService.class.getProtectionDomain().getCodeSource().getLocation().getPath());
    try (Stream<Path> files = Files.walk(classes)) {
      List<Path> offenders = files.filter(p -> p.toString().endsWith(".class"))
          .filter(p -> mutation.matcher(read(p)).find()).toList();
      assertThat(offenders).isEmpty();
    }
  }

  static String read(Path p) {
    try {
      return new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /** R6 #10: the schema accepts every category the service offers, RATING included. */
  @Test
  void everyCategoryIsStorable() {
    String who = "categories-" + System.nanoTime();
    for (AuditService.Category c : AuditService.Category.values()) {
      audit.record(c, "CATEGORY_CHECK", SUCCESS, who, "X", null, null);
    }
    assertThat(audit.query(actor(who), 0, 10).items()).extracting(AuditService.Event::category)
        .containsExactlyInAnyOrder("SECURITY", "CONFIG", "JOB_CONTROL", "EXPORT", "RATING");
  }

  @Test
  void recordTruncatesToColumnSizes() {
    String who = "t".repeat(150);
    audit.record(CONFIG, "TRUNCATE_CHECK", SUCCESS, who, "X", "i".repeat(200), "r".repeat(500));
    AuditService.Event e = audit.query(new AuditService.Filter(null, "TRUNCATE_CHECK", null, null, null, null), 0, 1).items().get(0);
    assertThat(e.actorName()).hasSize(100);
    assertThat(e.targetId()).hasSize(128);
    assertThat(e.reason()).hasSize(400);
  }

  @Test
  void queryFiltersPagesAndOrdersNewestFirst() {
    String who = "auditor-" + System.nanoTime();
    audit.record(SECURITY, "A1", SUCCESS, who, "T", "1", null);
    audit.record(CONFIG, "A2", DENIED, who, "T", "2", "why");
    audit.record(SECURITY, "A3", SUCCESS, who, "T", "3", null);
    AuditService.Page all = audit.query(actor(who), 0, 10);
    assertThat(all.total()).isEqualTo(3);
    assertThat(all.items()).extracting(AuditService.Event::action).containsExactly("A3", "A2", "A1");
    AuditService.Event a2 = all.items().get(1);
    assertThat(a2.category()).isEqualTo("CONFIG");
    assertThat(a2.outcome()).isEqualTo("DENIED");
    assertThat(a2.reason()).isEqualTo("why");
    assertThat(a2.targetType()).isEqualTo("T");
    assertThat(a2.targetId()).isEqualTo("2");
    assertThat(a2.id()).isLessThan(all.items().get(0).id());
    assertThat(a2.occurredAt()).isNotNull();

    AuditService.Page second = audit.query(actor(who), 1, 2);
    assertThat(second.items()).extracting(AuditService.Event::action).containsExactly("A1");
    assertThat(second.total()).isEqualTo(3);
    assertThat(second.page()).isEqualTo(1);
    assertThat(second.size()).isEqualTo(2);

    assertThat(audit.query(new AuditService.Filter("CONFIG", null, null, who, null, null), 0, 10).total()).isEqualTo(1);
    assertThat(audit.query(new AuditService.Filter(null, "A3", null, who, null, null), 0, 10).total()).isEqualTo(1);
    assertThat(audit.query(new AuditService.Filter(null, null, "DENIED", who, null, null), 0, 10).total()).isEqualTo(1);
    var now = Instant.now().atOffset(java.time.ZoneOffset.UTC);
    assertThat(audit.query(new AuditService.Filter(null, null, null, who, now.plusHours(1), null), 0, 10).total()).isZero();
    assertThat(audit.query(new AuditService.Filter(null, null, null, who, null, now.minusHours(1)), 0, 10).total()).isZero();
    assertThat(audit.query(new AuditService.Filter(null, null, null, who, now.minusHours(1), now.plusHours(1)), 0, 10).total()).isEqualTo(3);
    assertThat(audit.query(new AuditService.Filter("CONFIG", "A1", null, who, null, null), 0, 10).total()).isZero();
  }

  MockHttpServletRequestBuilder auditGet() {
    return get("/api/v1/audit").with(user("aud").authorities(() -> "VIEW_AUDIT"));
  }

  @Test
  void auditEndpointFiltersAndValidates() throws Exception {
    String who = "web-" + System.nanoTime();
    audit.record(SECURITY, "W1", SUCCESS, who, "T", "1", null);
    audit.record(CONFIG, "W2", DENIED, who, "T", "2", null);
    String from = Instant.now().minus(1, ChronoUnit.HOURS).toString();
    String to = Instant.now().plus(1, ChronoUnit.HOURS).toString();
    mvc.perform(auditGet().param("actor", who).param("category", "CONFIG").param("outcome", "DENIED").param("action", "W2")
            .param("from", from).param("to", to).param("page", "0").param("size", "5"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(1))
        .andExpect(jsonPath("$.size").value(5))
        .andExpect(jsonPath("$.items[0].action").value("W2"))
        .andExpect(jsonPath("$.items[0].actorName").value(who));
    mvc.perform(auditGet().param("actor", who)).andExpect(jsonPath("$.total").value(2)).andExpect(jsonPath("$.size").value(50));
    for (String[] bad : new String[][] {{"size", "0"}, {"size", "201"}, {"page", "-1"}, {"category", "NOPE"},
        {"outcome", "NOPE"}, {"from", "yesterday"}, {"action", "a".repeat(65)}}) {
      mvc.perform(auditGet().param(bad[0], bad[1])).andExpect(status().isBadRequest());
    }
  }
}
