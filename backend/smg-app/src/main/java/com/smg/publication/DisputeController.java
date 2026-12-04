package com.smg.publication;

import static com.smg.audit.AuditService.Category.RATING;
import static com.smg.audit.AuditService.Outcome.DENIED;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Manager-mediated dispute proposals on a result (PR-F059, DRD 45), audited (category RATING). Filing needs
 * RATE_RESULTS; a dispute is resolved once, by another user with APPROVE_OFFICIAL_RATING. Neither step changes the
 * score: that only happens through a new run or methodology.
 */
@RestController
@RequestMapping("/api/v1")
class DisputeController {
  record NewDispute(@NotBlank @Size(max = 2000) String reason, @Size(max = 1000) String evidenceRefs) {
  }

  record Resolution(@NotNull @Pattern(regexp = "ACCEPTED|REJECTED") String outcome,
      @NotBlank @Size(max = 2000) String rationale) {
  }

  record Dispute(long id, long scoreId, String openedBy, String reason, String evidenceRefs, String status,
      OffsetDateTime openedAt, String resolvedBy, String resolution, OffsetDateTime resolvedAt) {
  }

  private static final String COLUMNS = "SELECT d.id, d.score_id, o.username AS opened_by, d.reason, d.evidence_refs, "
      + "d.status, d.opened_at, r.username AS resolved_by, d.resolution, d.resolved_at FROM result_dispute d "
      + "JOIN app_user o ON o.id = d.opened_by LEFT JOIN app_user r ON r.id = d.resolved_by";

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final AuditService audit;
  private final Clock clock;

  DisputeController(JdbcClient jdbc, PlatformTransactionManager txManager, AuditService audit, Clock clock) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txManager);
    this.audit = audit;
    this.clock = clock;
  }

  @GetMapping("/competency-results/{scoreId}/disputes")
  @PreAuthorize("hasAuthority('VIEW_ASSESSMENTS')")
  List<Dispute> disputes(@PathVariable("scoreId") long scoreId) {
    requireScore(scoreId);
    return jdbc.sql(COLUMNS + " WHERE d.score_id = ? ORDER BY d.id").param(scoreId).query(Dispute.class).list();
  }

  @PostMapping("/competency-results/{scoreId}/disputes")
  @PreAuthorize("hasAuthority('RATE_RESULTS')")
  @ResponseStatus(HttpStatus.CREATED)
  Dispute open(@PathVariable("scoreId") long scoreId, @Valid @RequestBody NewDispute body, Authentication auth) {
    return tx.execute(s -> {
      requireScore(scoreId);
      KeyHolder key = new GeneratedKeyHolder();
      jdbc.sql("INSERT INTO result_dispute (score_id, opened_by, reason, evidence_refs, status, opened_at) "
          + "VALUES (?, ?, ?, ?, 'OPEN', ?)")
          .params(scoreId, userId(auth.getName()), body.reason(), body.evidenceRefs(), OffsetDateTime.now(clock))
          .update(key, "id");
      long id = key.getKey().longValue();
      audit.record(RATING, "DISPUTE_OPENED", SUCCESS, auth.getName(), "RESULT_DISPUTE", String.valueOf(id),
          body.reason());
      return byId(id);
    });
  }

  @PostMapping("/disputes/{id}/resolve")
  @PreAuthorize("hasAuthority('APPROVE_OFFICIAL_RATING')")
  Dispute resolve(@PathVariable("id") long id, @Valid @RequestBody Resolution body, Authentication auth) {
    String actor = auth.getName();
    String action = "DISPUTE_" + body.outcome();
    try {
      return tx.execute(s -> {
        jdbc.sql("SELECT id FROM result_dispute WHERE id = ? FOR UPDATE").param(id).query(Long.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown dispute"));
        Dispute d = byId(id);
        if (!d.status().equals("OPEN")) {
          throw new ResponseStatusException(HttpStatus.CONFLICT, "Only an open dispute can be resolved");
        }
        if (d.openedBy().equals(actor)) {
          throw new ResponseStatusException(HttpStatus.FORBIDDEN, "The opener cannot resolve their own dispute");
        }
        jdbc.sql("UPDATE result_dispute SET status = ?, resolved_by = ?, resolution = ?, resolved_at = ? "
            + "WHERE id = ?").params(body.outcome(), userId(actor), body.rationale(), OffsetDateTime.now(clock), id)
            .update();
        audit.record(RATING, action, SUCCESS, actor, "RESULT_DISPUTE", String.valueOf(id), body.rationale());
        return byId(id);
      });
    } catch (ResponseStatusException e) {
      if (e.getStatusCode().equals(HttpStatus.FORBIDDEN)) {
        audit.record(RATING, action, DENIED, actor, "RESULT_DISPUTE", String.valueOf(id), e.getReason());
      }
      throw e;
    }
  }

  private void requireScore(long scoreId) {
    if (jdbc.sql("SELECT COUNT(*) FROM competency_score WHERE id = ?").param(scoreId).query(Long.class).single() == 0) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown competency result");
    }
  }

  private Dispute byId(long id) {
    return jdbc.sql(COLUMNS + " WHERE d.id = ?").param(id).query(Dispute.class).single();
  }

  private long userId(String username) {
    return jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(username).query(Long.class).single();
  }
}
