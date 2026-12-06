package com.smg.scoring;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * PR-F058 calibration report over the adjudicated pilot sample: for the latest result per developer, competency and
 * scope, the latest review that carries an adjudicated reference. Every rate comes with its denominator and Wilson 95%
 * interval; the PRD targets are proposed, not binding.
 */
interface PilotCalibration {
  static final String TARGETS_STATUS = "Targets are proposed, not binding (PRD pilot targets, not yet approved).";
  static final double PRECISION_TARGET = 0.95;
  static final double ATTRIBUTION_TARGET = 0.98;
  static final double WITHIN_ONE_TARGET = 0.85;

  record Metric(long successes, long total, Double rate, Double low, Double high, double target) {
    static Metric of(long successes, long total, double target) {
      if (total == 0) {
        return new Metric(0, 0, null, null, null, target);
      }
      double[] ci = Wilson.interval(successes, total);
      return new Metric(successes, total, (double) successes / total, ci[0], ci[1], target);
    }
  }

  record Scope(String technology, Metric precision, Metric attribution, Metric withinOne) {
  }

  record FalsePositive(long scoreId, String technology, String developer, String competency, BigDecimal proficiency,
      String note) {
  }

  record Report(Long methodologyId, long adjudicated, Scope overall, List<Scope> byTechnology,
      List<FalsePositive> falsePositives, String targetsStatus) {
  }

  /** Successes and totals for precision, attribution and within-one, in that order. */
  final class Tally {
    final long[] n = new long[6];

    void add(Boolean claimValid, boolean accepted, Boolean attribution, BigDecimal reference, BigDecimal proficiency) {
      if (claimValid != null && accepted) {
        n[1]++;
        n[0] += claimValid ? 1 : 0;
      }
      if (attribution != null) {
        n[3]++;
        n[2] += attribution ? 1 : 0;
      }
      if (reference != null && accepted) {
        n[5]++;
        n[4] += proficiency.subtract(reference).abs().compareTo(BigDecimal.ONE) <= 0 ? 1 : 0;
      }
    }

    Scope scope(String technology) {
      return new Scope(technology, Metric.of(n[0], n[1], PRECISION_TARGET),
          Metric.of(n[2], n[3], ATTRIBUTION_TARGET), Metric.of(n[4], n[5], WITHIN_ONE_TARGET));
    }
  }

  static Report report(JdbcClient jdbc, Long methodologyId) {
    Tally all = new Tally();
    Map<String, Tally> byTech = new TreeMap<>();
    List<FalsePositive> falsePositives = new ArrayList<>();
    long[] count = new long[1];
    jdbc.sql("SELECT s.id, t.code, d.display_name, c.code, s.proficiency, r.reference_level, r.claim_valid, "
        + "r.attribution_correct, COALESCE(r.correction_note, '')" + PilotController.LATEST.replace(" FROM competency_score s ",
            " FROM competency_score s JOIN developer d ON d.id = s.developer_id JOIN competency c ON c.id = "
            + "s.competency_id JOIN technology t ON t.id = c.technology_id JOIN pilot_review r ON r.id = (SELECT "
            + "MAX(p.id) FROM pilot_review p WHERE p.score_id = s.id AND (p.reference_level IS NOT NULL OR "
            + "p.claim_valid IS NOT NULL OR p.attribution_correct IS NOT NULL)) ") + " ORDER BY s.id")
        .param(methodologyId).query(rs -> {
          BigDecimal proficiency = rs.getBigDecimal(5);
          Boolean claim = flag(rs.getObject(7, Integer.class));
          Boolean attribution = flag(rs.getObject(8, Integer.class));
          BigDecimal reference = rs.getBigDecimal(6);
          for (Tally t : List.of(all, byTech.computeIfAbsent(rs.getString(2), k -> new Tally()))) {
            t.add(claim, proficiency != null, attribution, reference, proficiency);
          }
          if (proficiency != null && Boolean.FALSE.equals(claim)) {
            falsePositives.add(new FalsePositive(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                proficiency, rs.getString(9)));
          }
          count[0]++;
        });
    List<Scope> scopes = new ArrayList<>();
    byTech.forEach((tech, t) -> scopes.add(t.scope(tech)));
    return new Report(methodologyId, count[0], all.scope("ALL"), scopes, falsePositives, TARGETS_STATUS);
  }

  private static Boolean flag(Integer i) {
    return i == null ? null : i == 1;
  }

  /** One row per metric and scope, then one per false positive; text cells are neutralised against spreadsheet formulas. */
  static String csv(Report r) {
    StringBuilder b = new StringBuilder("kind,scope,metric,successes,total,rate,ci95_low,ci95_high,target,detail\r\n");
    List<Scope> scopes = new ArrayList<>(List.of(r.overall()));
    scopes.addAll(r.byTechnology());
    for (Scope s : scopes) {
      metric(b, s.technology(), "precision_accepted_claims", s.precision());
      metric(b, s.technology(), "attribution_accuracy", s.attribution());
      metric(b, s.technology(), "within_1_of_reference", s.withinOne());
    }
    for (FalsePositive f : r.falsePositives()) {
      b.append("FALSE_POSITIVE,").append(cell(f.technology())).append(',').append(f.scoreId()).append(",,,,,,,")
          .append(cell(f.developer() + " / " + f.competency() + " / " + f.proficiency() + " / " + f.note()))
          .append("\r\n");
    }
    return b.append("NOTE,,,,,,,,,").append(cell(TARGETS_STATUS)).append("\r\n").toString();
  }

  private static void metric(StringBuilder b, String scope, String name, Metric m) {
    b.append("METRIC,").append(cell(scope)).append(',').append(name).append(',').append(m.successes()).append(',')
        .append(m.total()).append(',').append(num(m.rate())).append(',').append(num(m.low())).append(',')
        .append(num(m.high())).append(',').append(m.target()).append(",\r\n");
  }

  private static String num(Double d) {
    return d == null ? "" : String.valueOf(d);
  }

  /** Same rule as report/ReportFiles.FORMULA (that interface is package-private). */
  java.util.regex.Pattern FORMULA = java.util.regex.Pattern.compile("^[=+\\-@\\t\\r]");

  private static String cell(String s) {
    String v = FORMULA.matcher(s).find() ? "'" + s : s;
    return "\"" + v.replace("\"", "\"\"") + "\"";
  }
}
