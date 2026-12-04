package com.smg.intelligence;

import static com.smg.intelligence.IntelligenceDb.AS_OF;
import static com.smg.intelligence.IntelligenceDb.TODAY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.intelligence.IntelligenceController.Candidate;
import com.smg.intelligence.IntelligenceController.Cell;
import com.smg.intelligence.IntelligenceController.Column;
import com.smg.intelligence.IntelligenceController.DeveloperGaps;
import com.smg.intelligence.IntelligenceController.Gap;
import com.smg.intelligence.IntelligenceController.Heatmap;
import com.smg.intelligence.IntelligenceController.Page;
import com.smg.intelligence.IntelligenceController.Priority;
import com.smg.intelligence.IntelligenceController.RoleGaps;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

/** Heatmap cohorts, role gaps with unknowns, training priorities and staffing flags over a small team. */
class IntelligenceControllerTest {
  static final LocalDate JAN = LocalDate.of(2026, 1, 1);
  final IntelligenceDb db = new IntelligenceDb();
  long a;
  long b;
  long c;
  long d;
  long e;
  long zz;
  long plain;
  long ann;
  long bob;
  long cy;
  long eve;
  long annA;

  /**
   * Members today: ann, bob (role DEV since today; OLD ended today), eve (joined today, role only from tomorrow). cy
   * left today and dan joins tomorrow. Targets DEV: AA 8, AB 5, AC 4, AD 3, AE 6.
   */
  void team() {
    a = db.competency(db.taxonomy, "AA");
    b = db.competency(db.taxonomy, "AB");
    c = db.competency(db.taxonomy, "AC");
    d = db.competency(db.taxonomy, "AD");
    e = db.competency(db.taxonomy, "AE");
    long draft = db.draftTaxonomy();
    zz = db.competency(draft, "ZZ");
    long zy = db.competency(draft, "ZY");
    plain = db.methodology("plain");
    ann = db.developer("ann");
    bob = db.developer("bob");
    cy = db.developer("cy");
    long dan = db.developer("dan");
    eve = db.developer("eve");
    db.member(ann, JAN, null);
    db.member(bob, JAN, null);
    db.member(cy, JAN, TODAY);
    db.member(dan, TODAY.plusDays(1), null);
    db.member(eve, TODAY, null);
    db.role(ann, "DEV", JAN, null);
    db.role(bob, "OLD", JAN, TODAY);
    db.role(bob, "DEV", TODAY, null);
    db.role(eve, "DEV", TODAY.plusDays(1), null);
    for (long[] t : new long[][] {{a, 8}, {b, 5}, {c, 4}, {d, 3}, {e, 6}}) {
      db.target("DEV", t[0], (int) t[1]);
    }
    db.target("OLD", a, 1);
    annA = db.result(ann, a, "6", "80", db.pilot);
    db.result(bob, a, "4", "50", db.pilot);
    db.result(ann, b, null, "40", db.pilot);
    db.result(bob, b, "7", "49.99", db.pilot);
    db.result(ann, c, "5", "90", db.pilot);
    db.result(bob, c, "3", "90", plain);
    db.result(ann, d, "2", "70", db.pilot);
    db.result(ann, e, "6", "80", db.pilot);
    db.result(ann, zz, "1", "80", db.pilot);
    db.result(cy, a, "9", "90", db.pilot);
    db.result(cy, zy, "9", "90", db.pilot);
    db.result(bob, d, "9", "90", db.pilot, "k", db.retiredConfig());
  }

  @AfterEach
  void close() {
    db.close();
  }

  @Test
  void heatmapKeepsDenominatorMissingAndLowEciApartAndNeverAveragesMixedResults() {
    team();
    db.statements.set(0);
    Heatmap h = db.api.heatmap(db.team, 0, 50);
    assertThat(db.statements.get()).isEqualTo(4);
    assertThat(h.lowEciThreshold()).isEqualByComparingTo("50");
    assertThat(h.teamId()).isEqualTo(db.team);
    assertThat(h.asOf()).isEqualTo(TODAY);
    assertThat(h.competencies()).extracting(Column::code).containsExactly("AA", "AB", "AC", "AD", "AE",
        "ANGULAR_ENGINEERING", "JAVA_SPRING_BOOT_ENGINEERING", "ORACLE_SQL_ENGINEERING", "ZZ");
    assertThat(h.competencies().get(0)).isEqualTo(new Column(a, "AA", "AA name", 3, 2, 1, 0, false,
        new BigDecimal("5.00")));
    assertThat(h.competencies().get(1)).isEqualTo(new Column(b, "AB", "AB name", 3, 1, 2, 1, false,
        new BigDecimal("7.00")));
    assertThat(h.competencies().get(2)).isEqualTo(new Column(c, "AC", "AC name", 3, 2, 1, 0, true, null));
    assertThat(h.competencies().get(3)).isEqualTo(new Column(d, "AD", "AD name", 3, 1, 2, 0, false,
        new BigDecimal("2.00")));
    Column angular = h.competencies().get(5);
    assertThat(List.of(angular.denominator(), angular.scored(), angular.missingEvidence())).containsExactly(3, 0, 3);
    assertThat(angular.mean()).isNull();
    assertThat(angular.mixed()).isFalse();
    assertThat(h.developers().total()).isEqualTo(3);
    assertThat(h.developers().items()).extracting(IntelligenceController.Row::username)
        .containsExactly("ann", "bob", "eve");
    assertThat(h.developers().items()).extracting(IntelligenceController.Row::roleCode)
        .containsExactly("DEV", "DEV", null);
    IntelligenceController.Row first = h.developers().items().get(0);
    assertThat(first.displayName()).isEqualTo("ANN");
    assertThat(first.cells()).hasSize(9);
    assertThat(first.cells().get(0)).isEqualTo(new Cell(a, annA, new BigDecimal("6"), new BigDecimal("80"),
        "VERIFIED", false, db.pilot, "k", AS_OF.atOffset(ZoneOffset.UTC)));
    Cell insufficient = first.cells().get(1);
    assertThat(insufficient.evidenceState()).isEqualTo("INSUFFICIENT");
    assertThat(insufficient.proficiency()).isNull();
    assertThat(insufficient.lowEci()).isFalse();
    assertThat(h.developers().items().get(1).cells().get(1).lowEci()).isTrue();
    assertThat(h.developers().items().get(1).cells().get(0).lowEci()).isFalse();
    assertThat(h.developers().items().get(2).cells().get(0))
        .isEqualTo(new Cell(a, null, null, null, "MISSING", false, null, null, null));
    Page<IntelligenceController.Row> second = db.api.heatmap(db.team, 1, 2).developers();
    assertThat(second.items()).extracting(IntelligenceController.Row::username).containsExactly("eve");
    assertThat(List.of(second.total(), (long) second.page(), (long) second.size())).containsExactly(3L, 1L, 2L);
    assertThat(db.api.heatmap(db.team, 9, 2).developers().items()).isEmpty();
  }

  @Test
  void heatmapOfAnEmptyTeamListsTheActiveCompetenciesAndAnUnknownTeamIs404() {
    long aa = db.competency(db.taxonomy, "AA");
    db.competency(db.draftTaxonomy(), "AB");
    assertThat(db.api.competencies()).hasSize(4).first()
        .isEqualTo(new IntelligenceController.Competency(aa, "AA", "AA name"));
    Heatmap h = db.api.heatmap(db.team, 0, 50);
    assertThat(h.developers().items()).isEmpty();
    assertThat(h.competencies()).hasSize(4).allMatch(c -> c.denominator() == 0 && c.mean() == null);
    assertThatThrownBy(() -> db.api.heatmap(999_999, 0, 50)).isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("404").hasMessageContaining("Unknown team");
  }

  @Test
  void roleGapsUseTheCurrentRoleAndTreatInsufficientEvidenceAsUnknown() {
    team();
    db.statements.set(0);
    RoleGaps r = db.api.roleGaps(db.team, null, 0, 50);
    assertThat(r.lowEciThreshold()).isEqualByComparingTo("50");
    assertThat(db.statements.get()).isEqualTo(4);
    assertThat(r.asOf()).isEqualTo(TODAY);
    List<DeveloperGaps> devs = r.developers().items();
    assertThat(devs).extracting(DeveloperGaps::username).containsExactly("ann", "bob", "eve");
    assertThat(devs).extracting(DeveloperGaps::roleCode).containsExactly("DEV", "DEV", null);
    assertThat(devs.get(2).gaps()).isEmpty();
    assertThat(devs.get(0).displayName()).isEqualTo("ANN");
    List<Gap> annGaps = devs.get(0).gaps();
    assertThat(annGaps).extracting(Gap::competency).containsExactly("AA", "AB", "AC", "AD", "AE");
    assertThat(annGaps).extracting(Gap::status).containsExactly("GAP", "UNKNOWN", "MET", "GAP", "MET");
    assertThat(annGaps).extracting(Gap::target).containsExactly(8, 5, 4, 3, 6);
    assertThat(annGaps.get(0).gap()).isEqualByComparingTo("2");
    assertThat(annGaps.get(0).competencyId()).isEqualTo(a);
    assertThat(annGaps.get(0).result().scoreId()).isEqualTo(annA);
    assertThat(annGaps.get(1).gap()).isNull();
    assertThat(annGaps.get(1).result().evidenceState()).isEqualTo("INSUFFICIENT");
    assertThat(annGaps.get(2).gap()).isEqualByComparingTo("-1");
    assertThat(annGaps.get(4).gap()).isEqualByComparingTo("0");
    List<Gap> bobGaps = devs.get(1).gaps();
    assertThat(bobGaps).extracting(Gap::status).containsExactly("GAP", "MET", "GAP", "UNKNOWN", "UNKNOWN");
    assertThat(bobGaps.get(3).result().evidenceState()).isEqualTo("MISSING");

    assertThat(r.priorities()).extracting(Priority::competency).containsExactly("AA", "AD", "AC");
    assertThat(r.priorities().get(0)).isEqualTo(new Priority(a, "AA", 2, 2, 0, new BigDecimal("3.00"),
        new BigDecimal("6.00"), false));
    assertThat(r.priorities().get(1)).isEqualTo(new Priority(d, "AD", 2, 1, 1, new BigDecimal("1.00"),
        new BigDecimal("1.00"), false));
    assertThat(r.priorities().get(2)).isEqualTo(new Priority(c, "AC", 2, 1, 0, null, null, true));
    assertThat(r.unknowns()).extracting(Priority::competency).containsExactly("AB", "AD", "AE");
    assertThat(r.unknowns().get(0)).isEqualTo(new Priority(b, "AB", 2, 0, 1, null, null, false));
    assertThat(r.unknowns().get(2)).isEqualTo(new Priority(e, "AE", 2, 0, 1, null, null, false));

    Page<DeveloperGaps> second = db.api.roleGaps(db.team, null, 1, 2).developers();
    assertThat(second.items()).extracting(DeveloperGaps::username).containsExactly("eve");
    assertThat(second.total()).isEqualTo(3);
  }

  /** UI-02: org-wide gap, confidence and trend counts over the same canonical results as the team views. */
  @Test
  void insightsCountGapsConfidenceAndTheLastTenCanonicalSnapshots() {
    team();
    db.statements.set(0);
    IntelligenceController.Insights empty = db.api.insights();
    assertThat(empty.trend()).isEmpty();
    assertThat(db.statements.get()).isEqualTo(4);
    assertThat(empty.lowEciThreshold()).isEqualByComparingTo("50");
    assertThat(empty.gaps()).isEqualTo(new IntelligenceController.GapCounts(3, 4, 3));
    assertThat(empty.confidence()).isEqualTo(new IntelligenceController.Confidence(10, 1, 1));

    java.time.OffsetDateTime t0 = AS_OF.atOffset(ZoneOffset.UTC);
    long low = db.result(db.developer("low"), a, "5", "10", db.pilot);
    long none = db.result(db.developer("none"), a, null, "10", db.pilot);
    long fine = db.result(db.developer("fine"), a, "5", "90", db.pilot);
    long noEci = db.result(db.developer("noeci"), a, "5", null, db.pilot);
    db.snapshot(t0.minusDays(1), false, db.pilot, fine); // not canonical
    db.snapshot(t0.minusDays(99), true, db.pilot, fine); // the eleventh newest canonical one: dropped
    for (int i = 1; i <= 9; i++) {
      db.snapshot(t0.plusDays(i), true, db.pilot, fine);
    }
    long newest = db.snapshot(t0.plusDays(10), true, plain, low, none, fine, noEci);
    long emptySnapshot = db.snapshot(t0.plusDays(9).plusHours(1), true, plain);
    var trend = db.api.insights().trend();
    assertThat(trend).hasSize(10);
    assertThat(trend.get(9)).isEqualTo(new IntelligenceController.TrendPoint(newest, t0.plusDays(10), plain, 3, 1, 2));
    assertThat(trend.get(8)).isEqualTo(new IntelligenceController.TrendPoint(emptySnapshot, t0.plusDays(9).plusHours(1),
        plain, 0, 0, 0));
    assertThat(trend.get(0).finalizedAt()).isEqualTo(t0.plusDays(2));
    assertThat(trend.get(1)).extracting(IntelligenceController.TrendPoint::scored,
        IntelligenceController.TrendPoint::unscored, IntelligenceController.TrendPoint::lowEci).containsExactly(1, 0, 0);
  }

  /** PR-F059: a contributor with no observable evidence has incomplete coverage, never a low (or zero) score. */
  @Test
  void anUnobservableContributorHasIncompleteCoverageNotALowScore() {
    team();
    Column ab = db.api.heatmap(db.team, 0, 50).competencies().get(1);
    assertThat(List.of(ab.scored(), ab.missingEvidence())).containsExactly(1, 2);
    assertThat(ab.mean()).isEqualByComparingTo("7.00");
    Gap gap = db.api.roleGaps(null, ann, 0, 50).developers().items().get(0).gaps().stream()
        .filter(g -> g.competency().equals("AB")).findFirst().orElseThrow();
    assertThat(gap.status()).isEqualTo("UNKNOWN");
    assertThat(gap.gap()).isNull();
    assertThat(gap.result().proficiency()).isNull();
    assertThat(gap.result().evidenceState()).isEqualTo("INSUFFICIENT");
  }

  @Test
  void roleGapsOfOneDeveloperFollowAMergeAndNeedExactlyOneSubject() {
    team();
    long dup = db.developer("ann2");
    db.jdbc.sql("UPDATE developer SET status = 'MERGED', merged_into_id = ? WHERE id = ?").params(ann, dup).update();
    RoleGaps r = db.api.roleGaps(null, dup, 0, 50);
    assertThat(r.developers().items()).extracting(DeveloperGaps::developerId).containsExactly(ann);
    assertThat(r.priorities()).extracting(Priority::competency).containsExactly("AA", "AD");
    assertThat(r.priorities()).extracting(Priority::targeted).containsExactly(1, 1);
    assertThat(db.api.roleGaps(null, cy, 0, 50).developers().items().get(0).gaps()).isEmpty();
    for (Long[] both : new Long[][] {{null, null}, {db.team, ann}}) {
      assertThatThrownBy(() -> db.api.roleGaps(both[0], both[1], 0, 50)).hasMessageContaining("400")
          .hasMessageContaining("exactly one");
    }
    assertThatThrownBy(() -> db.api.roleGaps(null, 999_999L, 0, 50)).hasMessageContaining("404")
        .hasMessageContaining("Unknown developer");
    assertThatThrownBy(() -> db.api.roleGaps(999_999L, null, 0, 50)).hasMessageContaining("Unknown team");
  }

  @Test
  void staffingListsMatchesByNameAndFlagsLowCurrentEciWithoutExcludingIt() {
    team();
    long frank = db.developer("frank");
    db.result(frank, a, "5", null, db.pilot);
    db.result(eve, a, "9", "90", db.pilot, "k", db.retiredConfig());
    long gus = db.developer("gus");
    db.result(gus, a, "3", "90", db.pilot);
    long hal = db.developer("hal");
    db.result(hal, a, "2", "90", db.pilot);
    db.result(hal, b, "2", "90", db.pilot);
    db.statements.set(0);
    IntelligenceController.Staffing staffing = db.api.staffing(List.of(a, a, b), 5, 0, 50);
    assertThat(staffing.lowEciThreshold()).isEqualByComparingTo("50");
    // Unknown, not disqualified: dan (no result), eve (only a retired profile) and gus (no AB); hal is scored below.
    assertThat(staffing.unknownEvidence()).isEqualTo(3);
    Page<Candidate> p = staffing.candidates();
    assertThat(db.statements.get()).isEqualTo(2);
    assertThat(p.total()).isEqualTo(4);
    assertThat(p.items()).extracting(Candidate::username).containsExactly("ann", "bob", "cy", "frank");
    Candidate first = p.items().get(0);
    assertThat(first.developerId()).isEqualTo(ann);
    assertThat(first.displayName()).isEqualTo("ANN");
    assertThat(first.requested()).isEqualTo(2);
    assertThat(first.matches()).extracting(IntelligenceController.Match::competency).containsExactly("AA");
    assertThat(first.matches().get(0).result().scoreId()).isEqualTo(annA);
    assertThat(p.items()).extracting(x -> x.matches().get(0).result().lowEci()).containsExactly(false, true, false,
        true);
    assertThat(p.items().get(1).matches()).extracting(IntelligenceController.Match::competency).containsExactly("AB");
    assertThat(db.api.staffing(List.of(a, b), 5, 1, 3).candidates().items()).extracting(Candidate::username)
        .containsExactly("frank");
    assertThat(db.api.staffing(List.of(a, b, c), 0, 0, 50).candidates().items().get(0).matches())
        .extracting(IntelligenceController.Match::competency).containsExactly("AA", "AC");
  }

  /** At 80, ECI 50 and 70 join the cohort and get the flag; the threshold applied is returned. */
  @Test
  void aConfiguredThresholdChangesTheLowEciCohortAndFlags() {
    team();
    IntelligenceController strict = db.api("80");
    Heatmap h = strict.heatmap(db.team, 0, 50);
    assertThat(h.lowEciThreshold()).isEqualByComparingTo("80");
    assertThat(h.competencies()).extracting(Column::lowEci).startsWith(1, 1, 0, 1, 0);
    assertThat(db.api.heatmap(db.team, 0, 50).competencies()).extracting(Column::lowEci).startsWith(0, 1, 0, 0, 0);
    IntelligenceController.Staffing s = strict.staffing(List.of(d), 2, 0, 50);
    assertThat(s.lowEciThreshold()).isEqualByComparingTo("80");
    assertThat(s.candidates().items().get(0).matches().get(0).result().lowEci()).isTrue();
    assertThat(db.api.staffing(List.of(d), 2, 0, 50).candidates().items().get(0).matches().get(0).result().lowEci())
        .isFalse();
    assertThat(strict.roleGaps(db.team, null, 0, 50).lowEciThreshold()).isEqualByComparingTo("80");
  }

  /** U-02: a 50 x 20 team reads in a fixed number of statements (no N+1). */
  @Test
  void largeTeamReadsInAFixedNumberOfStatements() {
    List<Long> competencies = new java.util.ArrayList<>();
    for (int i = 0; i < 20; i++) {
      long comp = db.competency(db.taxonomy, String.format("A%02d", i));
      competencies.add(comp);
      db.target("DEV", comp, 7);
    }
    for (int dev = 0; dev < 50; dev++) {
      long id = db.developer(String.format("d%02d", dev));
      db.member(id, JAN, null);
      db.role(id, "DEV", JAN, null);
      for (long comp : competencies) {
        db.result(id, comp, String.valueOf(dev % 11), "60", db.pilot);
      }
    }
    db.statements.set(0);
    Heatmap h = db.api.heatmap(db.team, 0, 200);
    assertThat(h.developers().items()).hasSize(50).allMatch(r -> r.cells().size() == 23);
    RoleGaps r = db.api.roleGaps(db.team, null, 0, 200);
    assertThat(r.developers().items()).hasSize(50).allMatch(x -> x.gaps().size() == 20);
    Page<Candidate> s = db.api.staffing(competencies, 5, 0, 200).candidates();
    assertThat(s.total()).isPositive();
    assertThat(db.statements.get()).isEqualTo(10);
  }
}
