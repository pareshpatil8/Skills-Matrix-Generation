package com.smg.identity;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.smg.identity.DeveloperRoleController.Assign;
import com.smg.identity.DeveloperRoleController.Role;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;

/** Effective-dated roles: today's view, assignment ends the open period, checks and audit. */
class DeveloperRoleControllerTest {
  static final LocalDate TODAY = LocalDate.of(2026, 6, 1);
  final IdentityDb db = new IdentityDb();
  final DeveloperRoleController api = new DeveloperRoleController(db.jdbc, db.audit, db.identities,
      Clock.fixed(TODAY.atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
  final TestingAuthenticationToken admin = new TestingAuthenticationToken("admin", "x");
  final long ann;
  final long bob;

  DeveloperRoleControllerTest() {
    ann = developer(1, "ann");
    bob = developer(2, "bob");
    db.jdbc.sql("UPDATE taxonomy_version SET status = 'ACTIVE', active_slot = 1, approved_by = 1, "
        + "activated_at = CURRENT_TIMESTAMP").update();
    db.jdbc.sql("INSERT INTO role_target (taxonomy_version_id, role_code, competency_id, target_level) "
        + "SELECT taxonomy_version_id, 'DEV', MIN(id), 5 FROM competency GROUP BY taxonomy_version_id").update();
  }

  private long developer(int gitlabId, String username) {
    db.jdbc.sql("INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) VALUES (?, ?, ?, ?)")
        .params(db.gitlab, gitlabId, username, username).update();
    return db.developerId(username);
  }

  @AfterEach
  void close() {
    db.close();
  }

  @Test
  void assignmentEndsTheOpenPeriodAndTodaysRoleIsShown() {
    assertThat(api.assign(new Assign(ann, " DEV ", TODAY.minusDays(10)), admin).getStatusCode().value())
        .isEqualTo(201);
    verify(db.audit).record(CONFIG, "DEVELOPER_ROLE_ASSIGNED", SUCCESS, "admin", "DEVELOPER", String.valueOf(ann),
        "DEV from 2026-05-22");
    api.assign(new Assign(ann, "DEV", TODAY.plusDays(1)), admin);
    api.assign(new Assign(bob, "DEV", TODAY), admin);
    assertThat(api.current(null)).containsExactly(new Role(ann, "DEV", TODAY.minusDays(10), TODAY.plusDays(1)),
        new Role(bob, "DEV", TODAY, null));
    assertThat(api.current(bob)).containsExactly(new Role(bob, "DEV", TODAY, null));
    assertThat(db.count("SELECT COUNT(*) FROM developer_role WHERE developer_id = ? AND valid_to IS NULL", ann))
        .isOne();
  }

  @Test
  void aMergedDuplicateResolvesToItsCanonicalDeveloper() {
    db.jdbc.sql("UPDATE developer SET status = 'MERGED', merged_into_id = ? WHERE id = ?").params(ann, bob).update();
    api.assign(new Assign(bob, "DEV", TODAY), admin);
    assertThat(api.current(null)).extracting(Role::developerId).containsExactly(ann);
  }

  @Test
  void unknownRolesDevelopersAndEarlierStartsAreRefusedWithoutAudit() {
    api.assign(new Assign(ann, "DEV", TODAY), admin);
    assertThatThrownBy(() -> api.assign(new Assign(ann, "DEV", TODAY), admin)).hasMessageContaining("409");
    assertThatThrownBy(() -> api.assign(new Assign(ann, "DEV", TODAY.minusDays(1)), admin))
        .hasMessageContaining("409").hasMessageContaining("on or after");
    assertThatThrownBy(() -> api.assign(new Assign(bob, "NOPE", TODAY), admin)).hasMessageContaining("400")
        .hasMessageContaining("Unknown role code");
    assertThatThrownBy(() -> api.assign(new Assign(999_999L, "DEV", TODAY), admin)).hasMessageContaining("404");
    db.jdbc.sql("UPDATE taxonomy_version SET status = 'RETIRED', active_slot = NULL").update();
    assertThatThrownBy(() -> api.assign(new Assign(bob, "DEV", TODAY), admin)).hasMessageContaining("400");
    assertThat(api.current(bob)).isEmpty();
  }

  /** R7 #13: a back-dated start never shortens a closed period (one ended without a successor, e.g. by HR). */
  @Test
  void aBackDatedStartNeverRewritesAClosedPeriod() {
    db.jdbc.sql("INSERT INTO developer_role (developer_id, role_code, valid_from, valid_to) VALUES (?, 'OLD', ?, ?)")
        .params(ann, TODAY.minusDays(30), TODAY.minusDays(10)).update();
    assertThatThrownBy(() -> api.assign(new Assign(ann, "DEV", TODAY.minusDays(20)), admin))
        .hasMessageContaining("409").hasMessageContaining("ends after");
    api.assign(new Assign(ann, "DEV", TODAY.minusDays(10)), admin);
    assertThat(db.count("SELECT COUNT(*) FROM developer_role WHERE developer_id = ? AND role_code = 'OLD' "
        + "AND valid_to = DATE '2026-05-22'", ann)).isOne();
    assertThat(api.current(ann)).containsExactly(new Role(ann, "DEV", TODAY.minusDays(10), null));
  }

  @Test
  void noAuditWhenRefused() {
    assertThatThrownBy(() -> api.assign(new Assign(bob, "NOPE", TODAY), admin)).hasMessageContaining("400");
    verifyNoInteractions(db.audit);
  }
}
