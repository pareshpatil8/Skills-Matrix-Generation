package com.smg.ingest.gitlab;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Fresh migrated H2 (MODE=Oracle) with one GitLab endpoint (id in {@link #endpointId}) pointing at a stub. */
final class IngestDb implements AutoCloseable {
  final HikariDataSource ds = new HikariDataSource();
  final JdbcClient jdbc;
  final TestClock clock = new TestClock(Instant.parse("2026-06-01T00:00:00Z"));
  final long endpointId;
  final long aliasId;

  IngestDb(String baseUrl) {
    ds.setJdbcUrl("jdbc:h2:mem:i" + UUID.randomUUID() + ";MODE=Oracle;LOCK_TIMEOUT=10000");
    ds.setUsername("sa");
    ds.setMaximumPoolSize(8);
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    jdbc.sql("INSERT INTO app_user (id, username, display_name, password_hash) VALUES (1, 'u', 'U', '{bcrypt}x')").update();
    jdbc.sql("INSERT INTO credential_alias (alias, secret_ciphertext, key_id, created_by) VALUES ('gl', ?, 'k1', 1)")
        .param(new byte[] {1}).update();
    aliasId = jdbc.sql("SELECT id FROM credential_alias").query(Long.class).single();
    jdbc.sql("INSERT INTO source_endpoint (kind, name, base_url, credential_alias_id) VALUES ('GITLAB', 'gl', ?, ?)")
        .params(baseUrl, aliasId).update();
    endpointId = jdbc.sql("SELECT id FROM source_endpoint").query(Long.class).single();
  }

  /** Secrets resolve only for the test alias; URLs pass the policy unchanged. */
  GitLabEndpoints endpoints(GitLabClient.Sleeper sleeper) {
    return new GitLabEndpoints(ds, id -> id == aliasId ? GitLabStub.TOKEN : null, UnaryOperator.identity(),
        Duration.ofSeconds(5), sleeper);
  }

  long count(String sql, Object... params) {
    return jdbc.sql(sql).params(List.of(params)).query(Long.class).single();
  }

  @Override
  public void close() {
    ds.close();
  }

  static final class TestClock extends Clock {
    volatile Instant now;

    TestClock(Instant now) {
      this.now = now;
    }

    void advance(Duration d) {
      now = now.plus(d);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Instant instant() {
      return now;
    }
  }
}
