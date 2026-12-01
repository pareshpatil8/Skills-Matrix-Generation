package com.smg.evidence;

import java.math.BigDecimal;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Step 4: the developer has a contribution_link of the claimed role on the cited version
 * that is not flagged ambiguous. Unresolved attribution is
 * quarantined, never guessed.
 */
final class AttributionCheck implements Check {
  private final JdbcClient jdbc;

  AttributionCheck(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  record Link(long id, BigDecimal confidence) {}

  @Override
  public String check(Finding f, Part p) {
    return link(f, p).isEmpty() ? "ATTRIBUTION_UNRESOLVED" : null;
  }

  /** The most confident matching link that is not flagged ambiguous. */
  Optional<Link> link(Finding f, Part p) {
    return jdbc.sql("SELECT id, confidence FROM contribution_link WHERE object_version_id = ? AND developer_id = ? "
        + "AND role = ? AND ambiguity_reason IS NULL ORDER BY confidence DESC, id FETCH FIRST 1 ROWS ONLY")
        .params(p.versionId(), f.developerId(), f.contributionType())
        .query((rs, n) -> new Link(rs.getLong(1), rs.getBigDecimal(2))).optional();
  }
}
