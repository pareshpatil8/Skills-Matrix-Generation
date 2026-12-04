package com.smg.publication;

import static com.smg.audit.AuditService.Category.RATING;
import static com.smg.audit.AuditService.Outcome.DENIED;
import static com.smg.audit.AuditService.Outcome.SUCCESS;
import static com.smg.publication.PublicationDb.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.smg.audit.AuditService;
import com.smg.publication.DisputeController.Dispute;
import com.smg.publication.DisputeController.NewDispute;
import com.smg.publication.DisputeController.Resolution;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** PR-F059: a manager files a dispute, another user resolves it once; both audited, the score never changes. */
class DisputeControllerTest {
  final PublicationDb db = new PublicationDb();
  final AuditService audit = mock(AuditService.class);
  final DisputeController api = new DisputeController(db.jdbc, new DataSourceTransactionManager(db.ds), audit,
      Clock.fixed(NOW.toInstant(), ZoneOffset.UTC));
  final long score = db.score(db.ann, db.competencyA, "k", db.pilot, NOW, "VERIFIED");

  DisputeControllerTest() {
    for (String user : new String[] {"mgr", "boss"}) {
      db.insert("INSERT INTO app_user (username, display_name, password_hash) VALUES (?, ?, 'x')", user, user);
    }
  }

  @AfterEach
  void close() {
    db.close();
  }

  @Test
  void aDisputeIsAuditedVisibleOnTheResultAndLeavesTheScoreAlone() {
    Dispute d = api.open(score, new NewDispute("wrong repo", "MR 12"), RatingControllerTest.as("mgr"));
    assertThat(d).isEqualTo(new Dispute(d.id(), score, "mgr", "wrong repo", "MR 12", "OPEN", d.openedAt(), null,
        null, null));
    assertThat(d.openedAt().toInstant()).isEqualTo(NOW.toInstant());
    verify(audit).record(RATING, "DISPUTE_OPENED", SUCCESS, "mgr", "RESULT_DISPUTE", String.valueOf(d.id()),
        "wrong repo");
    assertThat(api.disputes(score)).containsExactly(d);
    assertThat(db.jdbc.sql("SELECT proficiency FROM competency_score WHERE id = ?").param(score)
        .query(BigDecimal.class).single()).isEqualByComparingTo("3.75");
  }

  @Test
  void anotherUserResolvesItOnceWithoutChangingTheScore() {
    Dispute d = api.open(score, new NewDispute("wrong repo", null), RatingControllerTest.as("mgr"));
    Dispute done = api.resolve(d.id(), new Resolution("ACCEPTED", "re-run"), RatingControllerTest.as("boss"));
    assertThat(done).isEqualTo(new Dispute(d.id(), score, "mgr", "wrong repo", null, "ACCEPTED", d.openedAt(),
        "boss", "re-run", done.resolvedAt()));
    assertThat(done.resolvedAt().toInstant()).isEqualTo(NOW.toInstant());
    verify(audit).record(RATING, "DISPUTE_ACCEPTED", SUCCESS, "boss", "RESULT_DISPUTE", String.valueOf(d.id()),
        "re-run");
    assertThat(RatingControllerTest.status(
        () -> api.resolve(d.id(), new Resolution("REJECTED", "late"), RatingControllerTest.as("boss"))))
        .isEqualTo("409 CONFLICT");
    assertThat(api.disputes(score)).containsExactly(done);
    assertThat(db.jdbc.sql("SELECT proficiency FROM competency_score WHERE id = ?").param(score)
        .query(BigDecimal.class).single()).isEqualByComparingTo("3.75");
  }

  @Test
  void theOpenerCannotResolveAndTheRefusalIsAudited() {
    Dispute d = api.open(score, new NewDispute("x", null), RatingControllerTest.as("mgr"));
    assertThat(RatingControllerTest.status(
        () -> api.resolve(d.id(), new Resolution("REJECTED", "me"), RatingControllerTest.as("mgr"))))
        .isEqualTo("403 FORBIDDEN");
    verify(audit).record(RATING, "DISPUTE_REJECTED", DENIED, "mgr", "RESULT_DISPUTE", String.valueOf(d.id()),
        "The opener cannot resolve their own dispute");
    assertThat(api.disputes(score)).extracting(Dispute::status).containsExactly("OPEN");
  }

  @Test
  void unknownResultsAndDisputesAreRefusedAndNoDisputesIsAnEmptyList() {
    assertThat(api.disputes(score)).isEqualTo(List.of());
    assertThat(RatingControllerTest.status(() -> api.disputes(-1))).isEqualTo("404 NOT_FOUND");
    assertThat(RatingControllerTest.status(
        () -> api.open(-1, new NewDispute("x", null), RatingControllerTest.as("mgr")))).isEqualTo("404 NOT_FOUND");
    verifyNoInteractions(audit);
    assertThat(RatingControllerTest.status(
        () -> api.resolve(-1, new Resolution("ACCEPTED", "x"), RatingControllerTest.as("boss"))))
        .isEqualTo("404 NOT_FOUND");
    verify(audit, never()).record(any(), any(), any(), any(), any(), any(), any());
    assertThat(db.count("SELECT COUNT(*) FROM result_dispute")).isZero();
  }
}
