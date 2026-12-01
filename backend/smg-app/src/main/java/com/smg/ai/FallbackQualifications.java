package com.smg.ai;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Stored benchmark qualification records (fallback_qualification, V13), one per model id. */
class FallbackQualifications {
  private final JdbcClient jdbc;

  FallbackQualifications(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  boolean isQualified(String model) {
    return jdbc.sql("SELECT COUNT(*) FROM fallback_qualification WHERE model_identifier = ?").param(model)
        .query(Integer.class).single() > 0;
  }
}
