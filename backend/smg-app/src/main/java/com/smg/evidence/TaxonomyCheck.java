package com.smg.evidence;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Step 2: the competency belongs to the cited taxonomy version, and that version is the ACTIVE one. */
final class TaxonomyCheck implements Check {
  private final JdbcClient jdbc;

  TaxonomyCheck(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public String check(Finding f, Part p) {
    return jdbc.sql("SELECT COUNT(*) FROM competency c JOIN taxonomy_version v ON v.id = c.taxonomy_version_id "
        + "WHERE c.id = ? AND v.id = ? AND v.status = 'ACTIVE'").params(f.competencyId(), f.taxonomyVersionId())
        .query(Long.class).single() == 0 ? "TAXONOMY_UNKNOWN" : null;
  }
}
