package com.smg.scoring;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Category.EXPORT;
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
import java.util.List;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Stream;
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

  static Review plain(long score, Outcome outcome, String note, String deviation) {
    return new Review(score, outcome, note, deviation, null, null, null, null, null);
  }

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
    pilot.review(plain(annC, Outcome.AGREE, " ", null), auth);
    pilot.review(plain(annC, Outcome.DISAGREE, "too high", "attribution missed a co-author"), auth);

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
    assertThat(pilot.review(plain(s, Outcome.AGREE, null, " "), auth).getStatusCode())
        .isEqualTo(HttpStatus.CREATED);
    verify(audit).record(CONFIG, "PILOT_REVIEW_RECORDED", SUCCESS, "reviewer", "COMPETENCY_RESULT",
        String.valueOf(s), "AGREE");
    assertThat(db.jdbc.sql("SELECT reviewer || '|' || outcome || '|' || COALESCE(correction_note, '-') || '|' || "
        + "COALESCE(deviation, '-') FROM pilot_review").query(String.class).single())
        .isEqualTo(reviewer + "|AGREE|-|-");
    MethodologyServiceTest.assertReason(() -> pilot.review(plain(s, Outcome.DISAGREE, null, null), auth),
        "A disagreement needs a correction note");
    MethodologyServiceTest.assertReason(() -> pilot.review(plain(s, Outcome.DISAGREE, "  ", null), auth),
        "A disagreement needs a correction note");
    MethodologyServiceTest.assertStatus(() -> pilot.review(plain(999_999, Outcome.AGREE, null, null), auth),
        HttpStatus.NOT_FOUND);
    verify(audit, times(1)).record(any(), any(), any(), any(), any(), any(), any());
    assertThat(db.count("pilot_review")).isOne();
  }

  Review adjudicated(long score, String level, Boolean claim, Boolean attribution, String note) {
    return new Review(score, claim == Boolean.FALSE ? Outcome.DISAGREE : Outcome.AGREE, note, null,
        level == null ? null : new BigDecimal(level), claim, attribution, null, null);
  }

  @Test
  void anAdjudicatedReviewStoresTheReferenceTheSecondReviewerAndTheSmeAdjudication() {
    long s = score(db.ann, db.competencyC, "2026-02-01 00:00:00", "6", "60", "VERIFIED", false);
    long second = db.user("second");
    pilot.review(new Review(s, Outcome.AGREE, null, null, new BigDecimal("7.5"), true, false, "second", null), auth);
    pilot.review(new Review(s, Outcome.AGREE, null, null, new BigDecimal("7.5"), true, false, "second", " "), auth);
    pilot.review(new Review(s, Outcome.AGREE, null, null, null, null, null, "", null), auth);
    pilot.review(new Review(s, Outcome.AGREE, null, null, new BigDecimal("4"), false, true, "second", "SME: 4"), auth);
    assertThat(db.jdbc.sql("SELECT COALESCE(CAST(reference_level AS VARCHAR(9)), '-') || '|' || COALESCE(CAST("
        + "claim_valid AS VARCHAR(9)), '-') || '|' || COALESCE(CAST(attribution_correct AS VARCHAR(9)), '-') || '|' "
        + "|| COALESCE(CAST(second_reviewer AS VARCHAR(9)), '-') || '|' || COALESCE(sme_adjudication, '-') FROM "
        + "pilot_review ORDER BY id").query(String.class).list()).containsExactly(
            "7.5|1|0|" + second + "|-", "7.5|1|0|" + second + "|-", "-|-|-|-|-", "4|0|1|" + second + "|SME: 4");
  }

  @Test
  void theSecondReviewerMustExistDifferFromTheReviewerAndPrecedeAnAdjudication() {
    long s = score(db.ann, db.competencyC, "2026-02-01 00:00:00", "6", "60", "VERIFIED", false);
    MethodologyServiceTest.assertReason(() -> pilot.review(
        new Review(s, Outcome.AGREE, null, null, null, null, null, null, "SME: 4"), auth),
        "An SME adjudication needs a second reviewer");
    MethodologyServiceTest.assertReason(() -> pilot.review(
        new Review(s, Outcome.AGREE, null, null, null, null, null, "reviewer", null), auth),
        "The second reviewer must be another user");
    MethodologyServiceTest.assertReason(() -> pilot.review(
        new Review(s, Outcome.AGREE, null, null, null, null, null, "nobody", null), auth),
        "Unknown second reviewer");
    assertThat(db.count("pilot_review")).isZero();
  }

  @Test
  void calibrationReportsPrecisionAttributionAndWithinOneWithDenominatorsIntervalsAndFalsePositives() {
    long annC = score(db.ann, db.competencyC, "2026-02-01 00:00:00", "7", "60", "VERIFIED", false);
    long bobC = score(db.bob, db.competencyC, "2026-02-01 00:00:00", "8", "60", "VERIFIED", false);
    long annD = score(db.ann, db.competencyD, "2026-02-01 00:00:00", "5", "60", "VERIFIED", false);
    long bobD = score(db.bob, db.competencyD, "2026-02-01 00:00:00", null, "0", "INSUFFICIENT", false);
    db.insert("INSERT INTO competency (taxonomy_version_id, technology_id, code, name) SELECT ?, technology_id, 'E', "
        + "'E' FROM competency WHERE id = ?", db.taxonomy, db.competencyC);
    long e = db.jdbc.sql("SELECT id FROM competency WHERE code = 'E'").query(Long.class).single();
    long unreviewed = score(db.ann, e, "2026-03-01 00:00:00", "5", "60", "VERIFIED", false);
    db.insert("INSERT INTO competency (taxonomy_version_id, technology_id, code, name) SELECT ?, technology_id, 'F', "
        + "'F' FROM competency WHERE id = ?", db.taxonomy, db.competencyC);
    long f = db.jdbc.sql("SELECT id FROM competency WHERE code = 'F'").query(Long.class).single();
    long claimless = score(db.ann, f, "2026-03-01 00:00:00", "3", "60", "VERIFIED", false);
    pilot.review(adjudicated(annC, "2", false, false, "superseded"), auth);
    pilot.review(adjudicated(annC, "7.5", true, true, null), auth);
    pilot.review(plain(annC, Outcome.AGREE, null, null), auth); // no reference: the adjudicated review stays
    pilot.review(adjudicated(bobC, null, false, false, "fabricated"), auth);
    pilot.review(adjudicated(annD, "6", true, null, null), auth);
    pilot.review(adjudicated(bobD, "5", true, true, null), auth); // not an accepted claim: only attribution counts
    pilot.review(plain(unreviewed, Outcome.AGREE, null, null), auth);
    pilot.review(adjudicated(claimless, "3", null, true, null), auth); // no claim verdict: only attribution and level

    PilotCalibration.Report none = pilot.calibration(null);
    assertThat(none.methodologyId()).isNull();
    assertThat(none.adjudicated()).isZero();
    assertThat(none.overall().precision()).isEqualTo(new PilotCalibration.Metric(0, 0, null, null, null, 0.95));
    activate();
    PilotCalibration.Report r = pilot.calibration(null);
    assertThat(r.methodologyId()).isEqualTo(m);
    assertThat(r.adjudicated()).isEqualTo(5);
    assertThat(r.targetsStatus()).contains("proposed, not binding");
    double[] two = Wilson.interval(2, 3);
    assertThat(r.overall().technology()).isEqualTo("ALL");
    assertThat(r.overall().precision()).isEqualTo(new PilotCalibration.Metric(2, 3, 2 / 3.0, two[0], two[1], 0.95));
    double[] threeOfFour = Wilson.interval(3, 4);
    assertThat(r.overall().attribution())
        .isEqualTo(new PilotCalibration.Metric(3, 4, 0.75, threeOfFour[0], threeOfFour[1], 0.98));
    double[] threeOfThree = Wilson.interval(3, 3);
    assertThat(r.overall().withinOne())
        .isEqualTo(new PilotCalibration.Metric(3, 3, 1.0, threeOfThree[0], threeOfThree[1], 0.85));
    double[] half = Wilson.interval(1, 2);
    double[] twoOfThree = two;
    double[] twoOfTwo = Wilson.interval(2, 2);
    double[] one = Wilson.interval(1, 1);
    assertThat(r.byTechnology()).containsExactly(
        new PilotCalibration.Scope("JAVA", new PilotCalibration.Metric(1, 2, 0.5, half[0], half[1], 0.95),
            new PilotCalibration.Metric(2, 3, 2 / 3.0, twoOfThree[0], twoOfThree[1], 0.98),
            new PilotCalibration.Metric(2, 2, 1.0, twoOfTwo[0], twoOfTwo[1], 0.85)),
        new PilotCalibration.Scope("SQL", new PilotCalibration.Metric(1, 1, 1.0, one[0], one[1], 0.95),
            new PilotCalibration.Metric(1, 1, 1.0, one[0], one[1], 0.98),
            new PilotCalibration.Metric(1, 1, 1.0, one[0], one[1], 0.85)));
    assertThat(r.falsePositives()).containsExactly(new PilotCalibration.FalsePositive(bobC, "JAVA", "Bob", "C",
        new BigDecimal("8"), "fabricated"));
    assertThat(pilot.calibration(m + 1).adjudicated()).isZero();
  }

  @Test
  void calibrationExportsCsvAndAuditsIt() {
    long s = score(db.bob, db.competencyC, "2026-02-01 00:00:00", "8", "60", "VERIFIED", false);
    pilot.review(adjudicated(s, "5", false, true, "say \"x\""), auth);
    activate();
    var res = pilot.calibrationCsv(m, auth);
    assertThat(res.getHeaders().getContentType().toString()).isEqualTo("text/csv");
    assertThat(res.getHeaders().getContentDisposition().getFilename()).isEqualTo("pilot-calibration.csv");
    String csv = new String(res.getBody(), java.nio.charset.StandardCharsets.UTF_8);
    assertThat(csv.split("\r\n")).hasSize(1 + 6 + 1 + 1).startsWith(
        "kind,scope,metric,successes,total,rate,ci95_low,ci95_high,target,detail",
        "METRIC,\"ALL\",precision_accepted_claims,0,1," + 0.0 + "," + Wilson.interval(0, 1)[0] + ","
            + Wilson.interval(0, 1)[1] + ",0.95,");
    assertThat(csv).contains("FALSE_POSITIVE,\"JAVA\"," + s + ",,,,,,,\"Bob / C / 8 / say \"\"x\"\"\"\r\n")
        .contains("METRIC,\"JAVA\",within_1_of_reference,0,1,")
        .endsWith("NOTE,,,,,,,,,\"" + PilotCalibration.TARGETS_STATUS + "\"\r\n");
    verify(audit).record(EXPORT, "PILOT_CALIBRATION_EXPORTED", SUCCESS, "reviewer", "METHODOLOGY", String.valueOf(m),
        null);
    String empty = new String(pilot.calibrationCsv(m + 1, auth).getBody(), java.nio.charset.StandardCharsets.UTF_8);
    assertThat(empty).contains("METRIC,\"ALL\",precision_accepted_claims,0,0,,,,0.95,\r\n");
  }

  @Test
  void csvCellsThatCouldBeFormulasAreNeutralised() {
    List<PilotCalibration.FalsePositive> fps = Stream.of("=a", "+a", "-a", "@a", "\ta", "\ra", "a").map(
        d -> new PilotCalibration.FalsePositive(1, "T", d, "C", BigDecimal.ONE, "n")).toList();
    PilotCalibration.Metric none = PilotCalibration.Metric.of(0, 0, 0.5);
    PilotCalibration.Scope sc = new PilotCalibration.Scope("ALL", none, none, none);
    String csv = PilotCalibration.csv(new PilotCalibration.Report(1L, 0, sc, List.of(), fps, "t"));
    assertThat(csv).contains(",\"'=a / C", ",\"'+a / C", ",\"'-a / C", ",\"'@a / C", ",\"'\ta / C", ",\"'\ra / C", ",\"a / C");
  }
}
