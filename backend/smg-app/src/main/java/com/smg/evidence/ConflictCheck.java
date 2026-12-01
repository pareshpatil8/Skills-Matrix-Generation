package com.smg.evidence;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Step 7 (contradiction): a current observation of the opposite claim type overlaps the cited span. */
final class ConflictCheck implements Check {
  private final JdbcClient jdbc;

  ConflictCheck(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public String check(Finding f, Part p) {
    return jdbc.sql("SELECT COUNT(*) FROM technical_observation o JOIN evidence_reference r ON r.observation_id = o.id "
        + "WHERE o.object_version_id = ? AND o.claim_type = ? AND r.path = ? AND r.line_from <= ? AND r.line_to >= ? "
        + "AND NOT EXISTS (SELECT 1 FROM technical_observation n WHERE n.supersedes_id = o.id)")
        .params(p.versionId(), ClaimValidators.OPPOSITE.getOrDefault(f.claimType(), "-"), f.path(), f.lineTo(),
            f.lineFrom())
        .query(Long.class).single() > 0 ? "CONTRADICTED" : null;
  }
}
