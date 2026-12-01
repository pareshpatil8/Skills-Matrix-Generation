package com.smg.taxonomy;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.DENIED;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import com.smg.taxonomy.Taxonomy.Comp;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Emerging-skill candidates (PR-F006). A candidate is a proposal in its own table: it is not a competency, so nothing
 * can score against it. Approval adds it to a DRAFT version, in the same transaction as the status change.
 */
@Service
class CandidateService {
  enum Status { PROPOSED, APPROVED, REJECTED }

  record Candidate(long id, String technologyCode, String code, String name, String rationale, int evidenceCount,
      Status status, String proposedBy, String decidedBy, OffsetDateTime decidedAt, Long taxonomyVersionId) {}

  private static final String SELECT = "SELECT id, technology_code, code, name, rationale, evidence_count, status, "
      + "proposed_by, decided_by, decided_at, taxonomy_version_id FROM skill_candidate";

  private final JdbcClient jdbc;
  private final AuditService audit;
  private final TaxonomyService taxonomy;

  CandidateService(JdbcClient jdbc, AuditService audit, TaxonomyService taxonomy) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.taxonomy = taxonomy;
  }

  @Transactional
  long propose(String technologyCode, String code, String name, String rationale, int evidenceCount, String actor) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql("INSERT INTO skill_candidate (technology_code, code, name, rationale, evidence_count, status, proposed_by) "
        + "VALUES (?, ?, ?, ?, ?, 'PROPOSED', ?)").params(technologyCode, code, name, rationale, evidenceCount, actor)
        .update(key, "id");
    long id = key.getKey().longValue();
    audit.record(CONFIG, "CANDIDATE_PROPOSED", SUCCESS, actor, "CANDIDATE", String.valueOf(id), technologyCode + "/" + code);
    return id;
  }

  /** Newest first; a null status lists all. */
  List<Candidate> list(Status status) {
    return status == null ? jdbc.sql(SELECT + " ORDER BY id DESC").query(Candidate.class).list()
        : jdbc.sql(SELECT + " WHERE status = ? ORDER BY id DESC").param(status.name()).query(Candidate.class).list();
  }

  /** The proposer cannot approve their own candidate (four-eyes). */
  @Transactional(noRollbackFor = SelfDecision.class)
  void approve(long id, long draftVersionId, String actor) {
    Candidate c = get(id);
    if (c.proposedBy().equals(actor)) {
      String reason = "The proposer of a candidate cannot approve it";
      audit.record(CONFIG, "CANDIDATE_APPROVED", DENIED, actor, "CANDIDATE", String.valueOf(id), reason);
      throw new SelfDecision(reason);
    }
    // The draft is checked and changed first; if the candidate turns out to be decided already, everything rolls back.
    taxonomy.addCompetency(draftVersionId, new Comp(c.technologyCode(), c.code(), c.name()), actor);
    decide(id, Status.APPROVED, draftVersionId, actor);
  }

  @Transactional
  void reject(long id, String actor) {
    decide(id, Status.REJECTED, null, actor);
  }

  private void decide(long id, Status status, Long versionId, String actor) {
    int rows = jdbc.sql("UPDATE skill_candidate SET status = ?, decided_by = ?, decided_at = CURRENT_TIMESTAMP, "
        + "taxonomy_version_id = ? WHERE id = ? AND status = 'PROPOSED'").params(status.name(), actor, versionId, id)
        .update();
    if (rows == 0) {
      get(id);
      throw new ResponseStatusException(HttpStatus.CONFLICT, "The candidate was already decided");
    }
    audit.record(CONFIG, "CANDIDATE_" + status, SUCCESS, actor, "CANDIDATE", String.valueOf(id), null);
  }

  private Candidate get(long id) {
    return jdbc.sql(SELECT + " WHERE id = ?").param(id).query(Candidate.class).optional()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown candidate"));
  }
}
