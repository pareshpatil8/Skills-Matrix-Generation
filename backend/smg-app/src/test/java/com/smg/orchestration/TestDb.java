package com.smg.orchestration;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** Fresh migrated H2 (MODE=Oracle) per test, or real Oracle when SMG_ORACLE_URL is set (throwaway schema). */
final class TestDb implements AutoCloseable {
  static final OrchestrationProperties PROPS =
      new OrchestrationProperties(3, Duration.ofSeconds(10), Duration.ofMinutes(10), 20);

  final HikariDataSource ds = new HikariDataSource();
  final JdbcClient jdbc;
  final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
  final boolean h2;

  TestDb() {
    String oracle = System.getenv("SMG_ORACLE_URL");
    h2 = oracle == null;
    if (h2) {
      ds.setJdbcUrl("jdbc:h2:mem:t" + UUID.randomUUID() + ";MODE=Oracle;LOCK_TIMEOUT=10000");
      ds.setUsername("sa");
    } else {
      ds.setJdbcUrl(oracle);
      ds.setUsername(System.getenv("SMG_ORACLE_USER"));
      ds.setPassword(System.getenv("SMG_ORACLE_PASSWORD"));
    }
    ds.setMaximumPoolSize(12);
    Flyway flyway = Flyway.configure().dataSource(ds).cleanDisabled(h2 || !"true".equals(System.getenv("SMG_ORACLE_ALLOW_CLEAN"))).load();
    if (!h2) {
      flyway.clean();
    }
    flyway.migrate();
    jdbc = JdbcClient.create(ds);
  }

  TaskEngine engine() {
    return new TaskEngine(ds, new DataSourceTransactionManager(ds), PROPS, clock);
  }

  String state(long id) {
    return jdbc.sql("SELECT state FROM analysis_task WHERE id = ?").param(id).query(String.class).single();
  }

  @Override
  public void close() {
    ds.close();
  }

  static final class MutableClock extends Clock {
    volatile Instant now;

    MutableClock(Instant now) {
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
