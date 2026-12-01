package com.smg.publication;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.DENIED;
import static com.smg.audit.AuditService.Outcome.SUCCESS;
import static com.smg.publication.PublicationDb.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.smg.audit.AuditService;
import com.smg.publication.RatingController.Decision;
import com.smg.publication.RatingController.NewRating;
import com.smg.publication.RatingController.Rating;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ResponseStatusException;

/** PR-F032 lifecycle: advisory and official ratings, decision by another user, audit, and no effect on the score. */
class RatingControllerTest {
  final PublicationDb db = new PublicationDb();
  final AuditService audit = mock(AuditService.class);
  final RatingController api = new RatingController(db.jdbc, new DataSourceTransactionManager(db.ds), audit,
      Clock.fixed(NOW.toInstant(), ZoneOffset.UTC));
  final long score = db.score(db.ann, db.competencyA, "k", db.pilot, NOW, "VERIFIED");

  RatingControllerTest() {
    for (String user : new String[] {"mgr", "boss"}) {
      db.insert("INSERT INTO app_user (username, display_name, password_hash) VALUES (?, ?, 'x')", user, user);
    }
  }

  @AfterEach
  void close() {
    db.close();
  }

  static Authentication as(String user) {
    return new UsernamePasswordAuthenticationToken(user, "x");
  }

  static NewRating rating(String kind) {
    return new NewRating(kind, new BigDecimal("7.50"), "why " + kind);
  }

  static String status(Runnable call) {
    try {
      call.run();
      return "none";
    } catch (ResponseStatusException e) {
      return e.getStatusCode().toString();
    }
  }

  @Test
  void selfAndManagerRatingsAreAdvisoryAndLeaveTheScoreAlone() {
    Rating self = api.rate(score, rating("SELF"), as("mgr"));
    assertThat(self).isEqualTo(new Rating(self.id(), score, "mgr", "SELF", new BigDecimal("7.50"), "ADVISORY",
        "why SELF", null, self.createdAt()));
    assertThat(self.createdAt().toInstant()).isEqualTo(NOW.toInstant());
    Rating manager = api.rate(score, rating("MANAGER"), as("mgr"));
    assertThat(manager.state()).isEqualTo("ADVISORY");
    assertThat(api.ratings(score)).extracting(Rating::id).containsExactly(self.id(), manager.id());
    verify(audit).record(CONFIG, "RATING_ADVISORY", SUCCESS, "mgr", "HUMAN_RATING", String.valueOf(self.id()),
        "why SELF");
    assertThat(db.jdbc.sql("SELECT proficiency FROM competency_score WHERE id = ?").param(score)
        .query(BigDecimal.class).single()).isEqualByComparingTo("3.75");
  }

  @Test
  void anOfficialRatingIsApprovedByAnotherUserAsANewRow() {
    Rating pending = api.rate(score, rating("OFFICIAL"), as("mgr"));
    assertThat(pending.state()).isEqualTo("OFFICIAL_PENDING");
    verify(audit).record(CONFIG, "RATING_OFFICIAL_PENDING", SUCCESS, "mgr", "HUMAN_RATING",
        String.valueOf(pending.id()), "why OFFICIAL");
    Rating approved = api.approve(pending.id(), new Decision("agreed"), as("boss"));
    assertThat(approved).isEqualTo(new Rating(approved.id(), score, "boss", "OFFICIAL", new BigDecimal("7.50"),
        "OFFICIAL_APPROVED", "agreed", pending.id(), approved.createdAt()));
    verify(audit).record(CONFIG, "RATING_OFFICIAL_APPROVED", SUCCESS, "boss", "HUMAN_RATING",
        String.valueOf(pending.id()), "agreed");
    assertThat(api.ratings(score)).extracting(Rating::state).containsExactly("OFFICIAL_PENDING", "OFFICIAL_APPROVED");
    assertThat(status(() -> api.reject(pending.id(), new Decision("late"), as("boss")))).isEqualTo("409 CONFLICT");
  }

  @Test
  void aRejectionIsRecordedAndOnlyPendingOfficialRatingsCanBeDecided() {
    Rating pending = api.rate(score, rating("OFFICIAL"), as("mgr"));
    Rating rejected = api.reject(pending.id(), new Decision("no"), as("boss"));
    assertThat(rejected.state()).isEqualTo("OFFICIAL_REJECTED");
    assertThat(rejected.decidesId()).isEqualTo(pending.id());
    Rating advisory = api.rate(score, rating("MANAGER"), as("mgr"));
    assertThat(status(() -> api.approve(advisory.id(), new Decision("x"), as("boss")))).isEqualTo("409 CONFLICT");
    assertThat(status(() -> api.approve(rejected.id(), new Decision("x"), as("mgr")))).isEqualTo("409 CONFLICT");
    assertThat(status(() -> api.approve(-1, new Decision("x"), as("boss")))).isEqualTo("404 NOT_FOUND");
  }

  @Test
  void theRaterCannotDecideTheirOwnRatingAndTheRefusalIsAudited() {
    Rating pending = api.rate(score, rating("OFFICIAL"), as("mgr"));
    assertThat(status(() -> api.approve(pending.id(), new Decision("me"), as("mgr")))).isEqualTo("403 FORBIDDEN");
    verify(audit).record(CONFIG, "RATING_OFFICIAL_APPROVED", DENIED, "mgr", "HUMAN_RATING",
        String.valueOf(pending.id()), "The rater cannot decide on their own rating");
    assertThat(status(() -> api.reject(pending.id(), new Decision("me"), as("mgr")))).isEqualTo("403 FORBIDDEN");
    assertThat(api.ratings(score)).extracting(Rating::state).containsExactly("OFFICIAL_PENDING");
  }

  @Test
  void unknownScoresAreRefusedAndNoRatingsIsAnEmptyList() {
    assertThat(api.ratings(score)).isEqualTo(List.of());
    assertThat(status(() -> api.ratings(-1))).isEqualTo("404 NOT_FOUND");
    assertThat(status(() -> api.rate(-1, rating("SELF"), as("mgr")))).isEqualTo("404 NOT_FOUND");
    assertThatThrownBy(() -> api.approve(-1, new Decision("x"), as("boss")))
        .isInstanceOf(ResponseStatusException.class);
    verifyNoInteractions(audit);
    assertThat(db.count("SELECT COUNT(*) FROM human_rating")).isZero();
  }

  /** The audit after a refused decision is recorded only for 403, not for other refusals. */
  @Test
  void otherRefusalsAreNotAuditedAsDenied() {
    assertThat(status(() -> api.reject(-1, new Decision("x"), as("boss")))).isEqualTo("404 NOT_FOUND");
    verify(audit, org.mockito.Mockito.never()).record(any(), any(), any(), any(), any(), any(), any());
  }
}
