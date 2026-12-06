package com.smg.scoring;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Category.EXPORT;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.Objects;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * UI-17 pilot validation (PR-F040, DRD §9.3): the latest result per developer, competency and scope of one methodology
 * (default: the ACTIVE one) with its latest review, score/ECI distributions, and append-only, audited reviews. A result
 * is low-confidence when its methodology's ECI policy capped it, so no fixed threshold is introduced (DRD 178).
 */
@RestController
@RequestMapping("/api/v1/pilot")
class PilotController {
  enum Outcome { AGREE, DISAGREE }

  /**
   * The optional adjudicated reference (PR-F058): the SME reference level, whether the accepted claim is valid, whether
   * the contributor attribution is right, the second reviewer's username and the SME's adjudication of discrepancies.
   */
  record Review(@Positive long scoreId, @NotNull Outcome outcome, @Size(max = 1000) String correctionNote,
      @Size(max = 1000) String deviation, @DecimalMin("0") @DecimalMax("10") BigDecimal referenceLevel,
      Boolean claimValid, Boolean attributionCorrect, @Size(max = 100) String secondReviewer,
      @Size(max = 1000) String smeAdjudication) {
  }

  record Result(long scoreId, long developerId, String developer, String competency, String scopeKey,
      String evidenceState, BigDecimal proficiency, BigDecimal eci, boolean lowConfidence, String outcome,
      String correctionNote, String deviation, String reviewer, OffsetDateTime reviewedAt) {
  }

  record Page(Long methodologyId, List<Result> items, long total, int page, int size) {
  }

  /** Ten equal bins: proficiency 0-10 (10 falls in the last bin), ECI 0-100; {@code noEci}: scored without an ECI. */
  record Cohort(int count, int[] proficiency, int[] eci, int noEci) {
    static Cohort of(List<BigDecimal[]> rows) {
      int[] p = new int[10];
      int[] e = new int[10];
      int noEci = 0;
      for (BigDecimal[] r : rows) {
        p[Math.min(9, r[0].intValue())]++;
        if (r[1] == null) {
          noEci++;
        } else {
          e[Math.min(9, r[1].intValue() / 10)]++;
        }
      }
      return new Cohort(rows.size(), p, e, noEci);
    }
  }

  /** Scored results split into confident and low-confidence cohorts; results without a score counted by state. */
  record Distribution(Long methodologyId, Cohort confident, Cohort lowConfidence, Map<String, Long> noScore) {
  }

  static final String LATEST = " FROM competency_score s WHERE s.methodology_version_id = ? AND s.as_of = "
      + "(SELECT MAX(x.as_of) FROM competency_score x WHERE x.developer_id = s.developer_id AND x.competency_id = "
      + "s.competency_id AND x.scope_key = s.scope_key AND x.methodology_version_id = s.methodology_version_id)";
  private static final String CAPPED = "CASE WHEN EXISTS (SELECT 1 FROM eci_breakdown b WHERE b.score_id = s.id "
      + "AND b.cap_reason IS NOT NULL) THEN 1 ELSE 0 END";

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final AuditService audit;
  private final Clock clock;

  PilotController(JdbcClient jdbc, PlatformTransactionManager txManager, AuditService audit, Clock clock) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txManager);
    this.audit = audit;
    this.clock = clock;
  }

  private Long methodology(Long requested) {
    return requested != null ? requested : jdbc.sql("SELECT id FROM methodology_version WHERE status = 'ACTIVE'")
        .query(Long.class).optional().orElse(null);
  }

  @GetMapping("/results")
  @PreAuthorize("hasAuthority('VIEW_ASSESSMENTS')")
  Page results(@RequestParam(name = "methodologyId", required = false) Long methodologyId,
      @RequestParam(name = "page", defaultValue = "0") @Min(0) @Max(1_000_000) int page,
      @RequestParam(name = "size", defaultValue = "20") @Min(1) @Max(100) int size) {
    Long m = methodology(methodologyId);
    long total = jdbc.sql("SELECT COUNT(*)" + LATEST).param(m).query(Long.class).single();
    List<Result> items = jdbc.sql("SELECT s.id AS score_id, s.developer_id, d.display_name AS developer, "
        + "c.code AS competency, s.scope_key, s.evidence_state, s.proficiency, s.eci, " + CAPPED + " AS low_confidence, "
        + "r.outcome, r.correction_note, r.deviation, u.username AS reviewer, r.reviewed_at" + LATEST.replace(
            " FROM competency_score s ", " FROM competency_score s JOIN developer d ON d.id = s.developer_id "
            + "JOIN competency c ON c.id = s.competency_id LEFT JOIN pilot_review r ON r.id = (SELECT MAX(p.id) "
            + "FROM pilot_review p WHERE p.score_id = s.id) LEFT JOIN app_user u ON u.id = r.reviewer ")
        + " ORDER BY s.id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY").params(m, page * size, size).query(Result.class)
        .list();
    return new Page(m, items, total, page, size);
  }

  @GetMapping("/distribution")
  @PreAuthorize("hasAuthority('VIEW_ASSESSMENTS')")
  Distribution distribution(@RequestParam(name = "methodologyId", required = false) Long methodologyId) {
    Long m = methodology(methodologyId);
    List<BigDecimal[]> confident = new ArrayList<>();
    List<BigDecimal[]> low = new ArrayList<>();
    Map<String, Long> noScore = new TreeMap<>();
    jdbc.sql("SELECT s.proficiency, s.eci, s.evidence_state, " + CAPPED + LATEST).param(m).query(rs -> {
      BigDecimal p = rs.getBigDecimal(1);
      if (p == null) {
        noScore.merge(rs.getString(3), 1L, Long::sum);
      } else {
        (rs.getInt(4) == 1 ? low : confident).add(new BigDecimal[] {p, rs.getBigDecimal(2)});
      }
    });
    return new Distribution(m, Cohort.of(confident), Cohort.of(low), noScore);
  }

  @GetMapping("/calibration")
  @PreAuthorize("hasAuthority('VIEW_ASSESSMENTS')")
  PilotCalibration.Report calibration(@RequestParam(name = "methodologyId", required = false) Long methodologyId) {
    return PilotCalibration.report(jdbc, methodology(methodologyId));
  }

  @GetMapping("/calibration.csv")
  @PreAuthorize("hasAuthority('EXPORT_REPORTS') and hasAuthority('VIEW_ASSESSMENTS')")
  ResponseEntity<byte[]> calibrationCsv(@RequestParam(name = "methodologyId", required = false) Long methodologyId,
      Authentication auth) {
    PilotCalibration.Report r = calibration(methodologyId);
    audit.record(EXPORT, "PILOT_CALIBRATION_EXPORTED", SUCCESS, auth.getName(), "METHODOLOGY",
        String.valueOf(r.methodologyId()), null);
    return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/csv"))
        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"pilot-calibration.csv\"")
        .body(PilotCalibration.csv(r).getBytes(StandardCharsets.UTF_8));
  }

  /** Reviewing is methodology work: authors and the approvers who rely on the sample (PR-F041) may record. */
  @PostMapping("/reviews")
  @PreAuthorize("hasAnyAuthority('MANAGE_METHODOLOGY', 'APPROVE_METHODOLOGY')")
  ResponseEntity<Void> review(@Valid @RequestBody Review body, Authentication auth) {
    String note = blankToNull(body.correctionNote());
    if (body.outcome() == Outcome.DISAGREE && note == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A disagreement needs a correction note");
    }
    String second = blankToNull(body.secondReviewer());
    String sme = blankToNull(body.smeAdjudication());
    if (sme != null && second == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "An SME adjudication needs a second reviewer");
    }
    if (Objects.equals(second, auth.getName())) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The second reviewer must be another user");
    }
    tx.executeWithoutResult(s -> {
      if (jdbc.sql("SELECT COUNT(*) FROM competency_score WHERE id = ?").param(body.scoreId()).query(Long.class)
          .single() == 0) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown competency result");
      }
      long reviewer = jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(auth.getName()).query(Long.class)
          .single();
      Long secondId = second == null ? null : jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(second)
          .query(Long.class).optional().orElseThrow(
              () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown second reviewer"));
      jdbc.sql("INSERT INTO pilot_review (score_id, reviewer, outcome, correction_note, deviation, reviewed_at, "
          + "reference_level, claim_valid, attribution_correct, second_reviewer, sme_adjudication) "
          + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)").params(Arrays.asList(body.scoreId(), reviewer,
          body.outcome().name(), note, blankToNull(body.deviation()), OffsetDateTime.now(clock),
          body.referenceLevel(), flag(body.claimValid()), flag(body.attributionCorrect()), secondId, sme)).update();
      audit.record(CONFIG, "PILOT_REVIEW_RECORDED", SUCCESS, auth.getName(), "COMPETENCY_RESULT",
          String.valueOf(body.scoreId()), body.outcome().name());
    });
    return ResponseEntity.status(HttpStatus.CREATED).build();
  }

  private static Integer flag(Boolean b) {
    return b == null ? null : b ? 1 : 0;
  }

  private static String blankToNull(String s) {
    return s == null || s.isBlank() ? null : s;
  }
}
