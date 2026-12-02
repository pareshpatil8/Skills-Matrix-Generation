package com.smg.scoring;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.smg.audit.AuditService;
import com.smg.scoring.PilotController.Outcome;
import com.smg.scoring.PilotController.Review;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;

/** UI-17 (PR-F040, DRD §9.3): latest results with reviews, separate cohorts, append-only audited reviews. */
class PilotControllerTest {
  final ScoringDb db = new ScoringDb();
  final AuditService audit = mock(AuditService.class);
  final PilotController pilot = new PilotController(db.jdbc, db.txm, audit, ScoringTaskTest.CLOCK);
  final long reviewer = db.user("reviewer");
  final Authentication auth = new TestingAuthenticationToken("reviewer", "x");
  final long m = db.methodology();

  @AfterEach
  void close() {
    db.close();
  }

  long score(long developer, long competency, String asOf, String proficiency, String eci, String state,
      boolean capped) {
    long id = insert("INSERT INTO competency_score (developer_id, competency_id, scope_key, methodology_version_id, "
        + "as_of, proficiency, eci, evidence_state, explanation_json) VALUES (?, ?, 'org', ?, TIMESTAMP '" + asOf
        + "', ?, ?, ?, '{}')", developer, competency, m, proficiency == null ? null : new BigDecimal(proficiency),
        eci == null ? null : new BigDecimal(eci), state);
    insert("INSERT INTO eci_breakdown (score_id, dimension_id, observed_value, cap_reason) SELECT ?, id, 0.5, ? "
        + "FROM eci_dimension WHERE code = 'RECENCY'", id, capped ? "STALE_EVIDENCE" : null);
    return id;
  }

  /** ScoringDb.insert rejects null parameters. */
  long insert(String sql, Object... params) {
    GeneratedKeyHolder key = new GeneratedKeyHolder();
    db.jdbc.sql(sql).params(Arrays.asList(params)).update(key, "id");
    return key.getKey().longValue();
  }

  void activate() {
    db.jdbc.sql("UPDATE methodology_version SET status = 'ACTIVE', active_slot = 1, activated_at = CURRENT_TIMESTAMP "
        + "WHERE id = ?").param(m).update();
  }

  @Test
  void resultsAreTheLatestPerDeveloperCompetencyAndScopeWithTheirLatestReview() {
    long old = score(db.ann, db.competencyC, "2026-01-01 00:00:00", "3", "40", "VERIFIED", false);
    long annC = score(db.ann, db.competencyC, "2026-02-01 00:00:00", "7.5", "80", "VERIFIED", true);
    long bobC = score(db.bob, db.competencyC, "2026-02-01 00:00:00", null, "10", "INSUFFICIENT", false);
    long annD = score(db.ann, db.competencyD, "2026-02-01 00:00:00", "5", "55", "PARTIAL", false);
    pilot.review(new Review(annC, Outcome.AGREE, " ", null), auth);
    pilot.review(new Review(annC, Outcome.DISAGREE, "too high", "attribution missed a co-author"), auth);

    // No ACTIVE methodology: nothing to show unless one is named.
    assertThat(pilot.results(null, 0, 20).items()).isEmpty();
    assertThat(pilot.results(null, 0, 20).methodologyId()).isNull();
    activate();
    PilotController.Page page = pilot.results(null, 0, 2);
    assertThat(page.methodologyId()).isEqualTo(m);
    assertThat(page.total()).isEqualTo(3);
    assertThat(page.items()).extracting(PilotController.Result::scoreId).containsExactly(annC, bobC);
    PilotController.Result r = page.items().get(0);
    assertThat(r).isEqualTo(new PilotController.Result(annC, db.ann, "Ann", "C", "org", "VERIFIED",
        new BigDecimal("7.5"), new BigDecimal("80"), true, "DISAGREE", "too high",
        "attribution missed a co-author", "reviewer", r.reviewedAt()));
    assertThat(r.reviewedAt()).isNotNull();
    PilotController.Result unreviewed = page.items().get(1);
    assertThat(unreviewed.lowConfidence()).isFalse();
    assertThat(unreviewed.outcome()).isNull();
    assertThat(unreviewed.reviewer()).isNull();
    assertThat(pilot.results(m, 1, 2).items()).extracting(PilotController.Result::scoreId).containsExactly(annD);
    assertThat(pilot.results(m, 0, 20).items()).extracting(PilotController.Result::scoreId).doesNotContain(old);
    assertThat(db.count("pilot_review")).isEqualTo(2);
  }

  @Test
  void distributionsReportLowConfidenceAndNoScoreCohortsSeparately() {
    score(db.ann, db.competencyC, "2026-01-01 00:00:00", "1", "5", "VERIFIED", false); // superseded below
    score(db.ann, db.competencyC, "2026-02-01 00:00:00", "10", "100", "VERIFIED", false);
    score(db.bob, db.competencyC, "2026-02-01 00:00:00", "4.9", "55", "VERIFIED", false);
    score(db.ann, db.competencyD, "2026-02-01 00:00:00", "2", "19.99", "PARTIAL", true);
    score(db.bob, db.competencyD, "2026-02-01 00:00:00", null, "0", "INSUFFICIENT", false);
    db.insert("INSERT INTO competency (taxonomy_version_id, technology_id, code, name) SELECT ?, technology_id, 'E', "
        + "'E' FROM competency WHERE id = ?", db.taxonomy, db.competencyC);
    long e = db.jdbc.sql("SELECT id FROM competency WHERE code = 'E'").query(Long.class).single();
    score(db.ann, e, "2026-02-01 00:00:00", null, "0", "UNVERIFIABLE", true);
    score(db.bob, e, "2026-02-01 00:00:00", null, "0", "INSUFFICIENT", false);
    db.insert("INSERT INTO competency (taxonomy_version_id, technology_id, code, name) SELECT ?, technology_id, 'F', "
        + "'F' FROM competency WHERE id = ?", db.taxonomy, db.competencyC);
    long f = db.jdbc.sql("SELECT id FROM competency WHERE code = 'F'").query(Long.class).single();
    score(db.ann, f, "2026-02-01 00:00:00", "3", null, "VERIFIED", false); // scored, no ECI (ScoringTask.NO_ECI)

    PilotController.Distribution d = pilot.distribution(m);
    assertThat(d.methodologyId()).isEqualTo(m);
    assertThat(d.confident().count()).isEqualTo(3);
    assertThat(d.confident().proficiency()).containsExactly(0, 0, 0, 1, 1, 0, 0, 0, 0, 1);
    assertThat(d.confident().eci()).containsExactly(0, 0, 0, 0, 0, 1, 0, 0, 0, 1);
    assertThat(d.confident().noEci()).isOne();
    assertThat(d.lowConfidence().noEci()).isZero();
    assertThat(d.lowConfidence().count()).isEqualTo(1);
    assertThat(d.lowConfidence().proficiency()).containsExactly(0, 0, 1, 0, 0, 0, 0, 0, 0, 0);
    assertThat(d.lowConfidence().eci()).containsExactly(0, 1, 0, 0, 0, 0, 0, 0, 0, 0);
    assertThat(d.noScore()).isEqualTo(Map.of("INSUFFICIENT", 2L, "UNVERIFIABLE", 1L));
    assertThat(pilot.distribution(null).confident().count()).isZero();
  }

  @Test
  void aReviewIsAuditedAndADisagreementNeedsANote() {
    long s = score(db.ann, db.competencyC, "2026-02-01 00:00:00", "6", "60", "VERIFIED", false);
    assertThat(pilot.review(new Review(s, Outcome.AGREE, null, " "), auth).getStatusCode())
        .isEqualTo(HttpStatus.CREATED);
    verify(audit).record(CONFIG, "PILOT_REVIEW_RECORDED", SUCCESS, "reviewer", "COMPETENCY_RESULT",
        String.valueOf(s), "AGREE");
    assertThat(db.jdbc.sql("SELECT reviewer || '|' || outcome || '|' || COALESCE(correction_note, '-') || '|' || "
        + "COALESCE(deviation, '-') FROM pilot_review").query(String.class).single())
        .isEqualTo(reviewer + "|AGREE|-|-");
    MethodologyServiceTest.assertReason(() -> pilot.review(new Review(s, Outcome.DISAGREE, null, null), auth),
        "A disagreement needs a correction note");
    MethodologyServiceTest.assertReason(() -> pilot.review(new Review(s, Outcome.DISAGREE, "  ", null), auth),
        "A disagreement needs a correction note");
    MethodologyServiceTest.assertStatus(() -> pilot.review(new Review(999_999, Outcome.AGREE, null, null), auth),
        HttpStatus.NOT_FOUND);
    verify(audit, times(1)).record(any(), any(), any(), any(), any(), any(), any());
    assertThat(db.count("pilot_review")).isOne();
  }
}
