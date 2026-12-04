package com.smg.scoring;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.DENIED;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.assessment.RunService;
import com.smg.audit.AuditService;
import java.time.Clock;
import com.smg.scoring.LevelDescriptors.LevelDescriptor;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.stream.Stream;
import java.util.Set;
import java.util.function.ToIntBiFunction;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;

/**
 * Methodology lifecycle (PR-F041): DRAFT -> PENDING (submit); PENDING -> ACTIVE (approve) or DRAFT (reject), each
 * with a recorded decision by a user other than the submitter. Activation is prospective, retires the previous ACTIVE
 * version, is audited and enqueues re-scoring from stored observations (PR-F042; SCORE never calls Qwen), all in one
 * transaction.
 */
@Service
class MethodologyService {
  private record Version(String name, String status, Long submittedBy) {
  }

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final AuditService audit;
  private final ScoringTask scoring;
  private final RunService runs;
  private final Clock clock;

  MethodologyService(JdbcClient jdbc, PlatformTransactionManager txManager, AuditService audit, ScoringTask scoring,
      RunService runs, Clock clock) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txManager);
    this.audit = audit;
    this.scoring = scoring;
    this.runs = runs;
    this.clock = clock;
  }

  /**
   * DRAFT to PENDING. The bound taxonomy must be ACTIVE or RETIRED (immutable, so indicators cannot drift after approval),
   * and params, gate bounds, every rule indicator and the level descriptors (PR-F057: every score maps to exactly one)
   * must be valid against it (400 with the reasons).
   */
  void submit(long id, String actor) {
    tx.executeWithoutResult(s -> {
      Version v = lock(id);
      if (!v.status().equals("DRAFT")) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a DRAFT methodology can be submitted");
      }
      if (jdbc.sql("SELECT t.status FROM taxonomy_version t JOIN methodology_version m ON m.taxonomy_version_id = t.id "
          + "WHERE m.id = ?").param(id).query(String.class).single().equals("DRAFT")) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "The methodology's taxonomy must be ACTIVE or RETIRED");
      }
      List<String> problems = problems(id);
      if (!problems.isEmpty()) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.join("; ", problems));
      }
      jdbc.sql("UPDATE methodology_version SET status = 'PENDING', submitted_by = ? WHERE id = ?")
          .params(userId(actor), id).update();
      audit.record(CONFIG, "METHODOLOGY_SUBMITTED", SUCCESS, actor, "METHODOLOGY", String.valueOf(id), v.name());
    });
  }

  private List<String> problems(long id) {
    Methodology m;
    try {
      m = Methodology.load(jdbc, id);
    } catch (JacksonException e) {
      return List.of(reason(e));
    }
    Set<String> known = Set.copyOf(jdbc.sql("SELECT c.code || '/' || i.code FROM competency_indicator i "
        + "JOIN competency c ON c.id = i.competency_id WHERE c.taxonomy_version_id = ?").param(m.taxonomyVersionId())
        .query(String.class).list());
    return Stream.concat(m.params().mapping().stream().flatMap(r -> r.indicators().stream())
        .filter(c -> !known.contains(c)).distinct().map(c -> "Unknown indicator " + c),
        LevelDescriptors.problems(LevelDescriptors.load(jdbc, id), technologies(m.taxonomyVersionId())).stream())
        .toList();
  }

  private Set<String> technologies(long taxonomyVersionId) {
    return Set.copyOf(jdbc.sql("SELECT code FROM technology WHERE taxonomy_version_id = ?").param(taxonomyVersionId)
        .query(String.class).list());
  }

  private static String reason(JacksonException e) {
    return e.getCause() instanceof IllegalArgumentException bad ? bad.getMessage() : "Methodology params are invalid";
  }

  /**
   * UI-13: a new DRAFT copying the taxonomy, mapping-rule version, params and level descriptors of {@code sourceId};
   * returns its id.
   */
  long draft(long sourceId, String name, String actor) {
    return tx.execute(s -> {
      try {
        if (jdbc.sql("INSERT INTO methodology_version (name, taxonomy_version_id, mapping_rule_version, params_json, "
            + "status) SELECT ?, taxonomy_version_id, mapping_rule_version, params_json, 'DRAFT' "
            + "FROM methodology_version WHERE id = ?").params(name, sourceId).update() == 0) {
          throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown methodology version");
        }
      } catch (DuplicateKeyException e) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "A methodology with this name already exists");
      }
      long id = jdbc.sql("SELECT id FROM methodology_version WHERE name = ?").param(name).query(Long.class).single();
      jdbc.sql("INSERT INTO level_descriptor (methodology_version_id, technology_code, score_level, label, "
          + "interpretation) SELECT ?, technology_code, score_level, label, interpretation FROM level_descriptor "
          + "WHERE methodology_version_id = ?").params(id, sourceId).update();
      audit.record(CONFIG, "METHODOLOGY_DRAFTED", SUCCESS, actor, "METHODOLOGY", String.valueOf(id),
          name + " from " + sourceId);
      return id;
    });
  }

  /** UI-13: replaces a DRAFT's params after strict validation (400 with the reason); other states are immutable. */
  void edit(long id, String paramsJson, String actor) {
    tx.executeWithoutResult(s -> {
      Version v = lock(id);
      if (!v.status().equals("DRAFT")) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a DRAFT methodology can be edited");
      }
      try {
        Methodology.Params.parse(paramsJson);
      } catch (JacksonException e) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, reason(e));
      }
      jdbc.sql("UPDATE methodology_version SET params_json = ? WHERE id = ?").params(paramsJson, id).update();
      audit.record(CONFIG, "METHODOLOGY_EDITED", SUCCESS, actor, "METHODOLOGY", String.valueOf(id), v.name());
    });
  }

  /**
   * UI-13 / PR-F057: replaces a DRAFT's level descriptors with a complete set (400 with the reasons); other states are
   * immutable, so earlier versions keep their descriptors.
   */
  void editLevels(long id, List<LevelDescriptor> levels, String actor) {
    tx.executeWithoutResult(s -> {
      Version v = lock(id);
      if (!v.status().equals("DRAFT")) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a DRAFT methodology can be edited");
      }
      long taxonomy = jdbc.sql("SELECT taxonomy_version_id FROM methodology_version WHERE id = ?").param(id)
          .query(Long.class).single();
      List<String> problems = LevelDescriptors.problems(levels, technologies(taxonomy));
      if (!problems.isEmpty()) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.join("; ", problems));
      }
      jdbc.sql("DELETE FROM level_descriptor WHERE methodology_version_id = ?").param(id).update();
      levels.forEach(d -> jdbc.sql("INSERT INTO level_descriptor (methodology_version_id, technology_code, "
          + "score_level, label, interpretation) VALUES (?, ?, ?, ?, ?)")
          .params(id, d.technology(), d.level(), d.label(), d.interpretation()).update());
      audit.record(CONFIG, "METHODOLOGY_LEVELS_EDITED", SUCCESS, actor, "METHODOLOGY", String.valueOf(id), v.name());
    });
  }

  /**
   * Approves on recorded sampled-validation evidence (PR-F041) and activates; returns the number of re-scoring tasks
   * enqueued in the same transaction.
   */
  int approve(long id, String actor, String sampleReviewRef) {
    return decide(id, actor, "APPROVED", null, sampleReviewRef, (v, now) -> {
      jdbc.sql("UPDATE methodology_version SET status = 'RETIRED', active_slot = NULL WHERE status = 'ACTIVE'")
          .update();
      jdbc.sql("UPDATE methodology_version SET status = 'ACTIVE', active_slot = 1, activated_at = ? WHERE id = ?")
          .params(now, id).update();
      audit.record(CONFIG, "METHODOLOGY_APPROVED", SUCCESS, actor, "METHODOLOGY", String.valueOf(id), sampleReviewRef);
      audit.record(CONFIG, "METHODOLOGY_ACTIVATED", SUCCESS, actor, "METHODOLOGY", String.valueOf(id), v.name());
      return rescore(id);
    });
  }

  /** PENDING back to DRAFT with a recorded rationale. */
  void reject(long id, String actor, String rationale) {
    decide(id, actor, "REJECTED", rationale, null, (v, now) -> {
      jdbc.sql("UPDATE methodology_version SET status = 'DRAFT' WHERE id = ?").param(id).update();
      audit.record(CONFIG, "METHODOLOGY_REJECTED", SUCCESS, actor, "METHODOLOGY", String.valueOf(id), rationale);
      return 0;
    });
  }

  /**
   * Records a decision on a PENDING version by someone other than its submitter, then applies {@code outcome}, all in
   * one transaction. A refused self-decision is audited after the rollback.
   */
  private int decide(long id, String actor, String decision, String rationale, String sampleReviewRef,
      ToIntBiFunction<Version, OffsetDateTime> outcome) {
    try {
      return tx.execute(s -> {
        // All version rows are locked in id order, so concurrent decisions queue up instead of deadlocking.
        jdbc.sql("SELECT id FROM methodology_version ORDER BY id FOR UPDATE").query(Long.class).list();
        Version v = lock(id);
        if (!v.status().equals("PENDING")) {
          throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a PENDING methodology can be decided");
        }
        long approver = userId(actor);
        if (Long.valueOf(approver).equals(v.submittedBy())) {
          throw new ResponseStatusException(HttpStatus.FORBIDDEN,
              "The submitter cannot decide on their own methodology");
        }
        OffsetDateTime now = OffsetDateTime.now(clock);
        jdbc.sql("INSERT INTO method_approval (methodology_version_id, approver, decision, decided_at, rationale, "
            + "sample_review_ref) VALUES (?, ?, ?, ?, ?, ?)").params(id, approver, decision, now, rationale,
            sampleReviewRef).update();
        return outcome.applyAsInt(v, now);
      });
    } catch (ResponseStatusException e) {
      if (e.getStatusCode().equals(HttpStatus.FORBIDDEN)) {
        audit.record(CONFIG, "METHODOLOGY_" + decision, DENIED, actor, "METHODOLOGY", String.valueOf(id),
            e.getReason());
      }
      throw e;
    }
  }

  /**
   * One RESCORE run per scope already scored, copying the frozen scope of that scope's latest published run with
   * frozen members (a running run may have none yet), each with its SCORE task, all in the activation transaction.
   */
  private int rescore(long id) {
    List<Long> sources = jdbc.sql("SELECT MAX(r.id) FROM assessment_run r WHERE r.members_frozen_at IS NOT NULL "
        + "AND r.publication_state <> 'UNPUBLISHED' AND EXISTS (SELECT 1 FROM competency_score s "
        + "WHERE s.scope_key = r.scope_key) GROUP BY r.scope_key").query(Long.class).list();
    sources.forEach(source -> scoring.enqueue(runs.rescoreRun(source, id), id));
    return sources.size();
  }

  private Version lock(long id) {
    return jdbc.sql("SELECT name, status, submitted_by FROM methodology_version WHERE id = ? FOR UPDATE").param(id)
        .query(Version.class).optional()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown methodology version"));
  }

  private long userId(String username) {
    return jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(username).query(Long.class).single();
  }
}
