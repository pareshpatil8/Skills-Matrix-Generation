package com.smg.publication;

import static com.smg.audit.AuditService.Category.RATING;
import static com.smg.audit.AuditService.Outcome.DENIED;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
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
 * Optional human ratings of a result (PR-F032), insert-only and audited (category RATING); they never change the
 * automated score. Filing one needs RATE_RESULTS.
 * SELF and MANAGER ratings are ADVISORY. An OFFICIAL rating is OFFICIAL_PENDING until another user with
 * APPROVE_OFFICIAL_RATING approves or rejects it; the decision is a new row. A refused self-decision is audited.
 */
@RestController
@RequestMapping("/api/v1")
class RatingController {
  record NewRating(@NotNull @Pattern(regexp = "SELF|MANAGER|OFFICIAL") String kind,
      @NotNull @DecimalMin("0") @DecimalMax("10") @Digits(integer = 2, fraction = 2) BigDecimal rating,
      @NotBlank @Size(max = 2000) String rationale) {
  }

  record Decision(@NotBlank @Size(max = 2000) String rationale) {
  }

  record Rating(long id, long scoreId, String rater, String kind, BigDecimal rating, String state, String rationale,
      Long decidesId, OffsetDateTime createdAt) {
  }

  private record Pending(long scoreId, long raterId, BigDecimal rating, String ratingState) {
  }

  private static final String COLUMNS = "SELECT h.id, h.score_id, u.username AS rater, h.kind, h.rating, "
      + "h.rating_state AS state, h.rationale, h.decides_id, h.created_at FROM human_rating h "
      + "JOIN app_user u ON u.id = h.rater_id";

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final AuditService audit;
  private final Clock clock;

  RatingController(JdbcClient jdbc, PlatformTransactionManager txManager, AuditService audit, Clock clock) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txManager);
    this.audit = audit;
    this.clock = clock;
  }

  @GetMapping("/competency-results/{scoreId}/ratings")
  @PreAuthorize("hasAuthority('VIEW_ASSESSMENTS')")
  List<Rating> ratings(@PathVariable("scoreId") long scoreId) {
    requireScore(scoreId);
    return jdbc.sql(COLUMNS + " WHERE h.score_id = ? ORDER BY h.id").param(scoreId).query(Rating.class).list();
  }

  @PostMapping("/competency-results/{scoreId}/ratings")
  @PreAuthorize("hasAuthority('RATE_RESULTS')")
  @ResponseStatus(HttpStatus.CREATED)
  Rating rate(@PathVariable("scoreId") long scoreId, @Valid @RequestBody NewRating body, Authentication auth) {
    return tx.execute(s -> {
      requireScore(scoreId);
      String state = body.kind().equals("OFFICIAL") ? "OFFICIAL_PENDING" : "ADVISORY";
      long id = insert(scoreId, auth.getName(), body.kind(), body.rating(), state, body.rationale(), null);
      audit.record(RATING, "RATING_" + state, SUCCESS, auth.getName(), "HUMAN_RATING", String.valueOf(id),
          body.rationale());
      return byId(id);
    });
  }

  @PostMapping("/ratings/{id}/approve")
  @PreAuthorize("hasAuthority('APPROVE_OFFICIAL_RATING')")
  Rating approve(@PathVariable("id") long id, @Valid @RequestBody Decision body, Authentication auth) {
    return decide(id, auth.getName(), "OFFICIAL_APPROVED", body.rationale());
  }

  @PostMapping("/ratings/{id}/reject")
  @PreAuthorize("hasAuthority('APPROVE_OFFICIAL_RATING')")
  Rating reject(@PathVariable("id") long id, @Valid @RequestBody Decision body, Authentication auth) {
    return decide(id, auth.getName(), "OFFICIAL_REJECTED", body.rationale());
  }

  private Rating decide(long id, String actor, String state, String rationale) {
    try {
      return tx.execute(s -> {
        Pending p = jdbc.sql("SELECT score_id, rater_id, rating, rating_state FROM human_rating WHERE id = ? "
            + "FOR UPDATE").param(id).query(Pending.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown rating"));
        if (!p.ratingState().equals("OFFICIAL_PENDING")
            || jdbc.sql("SELECT COUNT(*) FROM human_rating WHERE decides_id = ?").param(id).query(Long.class)
                .single() > 0) {
          throw new ResponseStatusException(HttpStatus.CONFLICT, "Only an undecided OFFICIAL_PENDING rating can be "
              + "decided");
        }
        if (userId(actor) == p.raterId()) {
          throw new ResponseStatusException(HttpStatus.FORBIDDEN, "The rater cannot decide on their own rating");
        }
        long decision = insert(p.scoreId(), actor, "OFFICIAL", p.rating(), state, rationale, id);
        audit.record(RATING, "RATING_" + state, SUCCESS, actor, "HUMAN_RATING", String.valueOf(id), rationale);
        return byId(decision);
      });
    } catch (ResponseStatusException e) {
      if (e.getStatusCode().equals(HttpStatus.FORBIDDEN)) {
        audit.record(RATING, "RATING_" + state, DENIED, actor, "HUMAN_RATING", String.valueOf(id), e.getReason());
      }
      throw e;
    }
  }

  private void requireScore(long scoreId) {
    if (jdbc.sql("SELECT COUNT(*) FROM competency_score WHERE id = ?").param(scoreId).query(Long.class).single() == 0) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown competency result");
    }
  }

  private long insert(long scoreId, String actor, String kind, BigDecimal rating, String state, String rationale,
      Long decides) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql("INSERT INTO human_rating (score_id, rater_id, kind, rating, rating_state, rationale, decides_id, "
        + "created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
        .params(scoreId, userId(actor), kind, rating, state, rationale, decides, OffsetDateTime.now(clock))
        .update(key, "id");
    return key.getKey().longValue();
  }

  private Rating byId(long id) {
    return jdbc.sql(COLUMNS + " WHERE h.id = ?").param(id).query(Rating.class).single();
  }

  private long userId(String username) {
    return jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(username).query(Long.class).single();
  }
}
