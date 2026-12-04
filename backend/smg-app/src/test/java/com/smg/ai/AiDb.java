package com.smg.ai;

import com.zaxxer.hikari.HikariDataSource;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** Fresh migrated H2 (MODE=Oracle) per test, or real Oracle when SMG_ORACLE_URL is set (throwaway schema). */
final class AiDb implements AutoCloseable {
  final HikariDataSource ds = new HikariDataSource();
  final DataSourceTransactionManager tx = new DataSourceTransactionManager(ds);
  final JdbcClient jdbc;

  AiDb() {
    String oracle = System.getenv("SMG_ORACLE_URL");
    boolean h2 = oracle == null;
    if (h2) {
      ds.setJdbcUrl("jdbc:h2:mem:ai" + UUID.randomUUID() + ";MODE=Oracle;LOCK_TIMEOUT=10000");
      ds.setUsername("sa");
    } else {
      ds.setJdbcUrl(oracle);
      ds.setUsername(System.getenv("SMG_ORACLE_USER"));
      ds.setPassword(System.getenv("SMG_ORACLE_PASSWORD"));
    }
    ds.setMaximumPoolSize(12);
    Flyway flyway = Flyway.configure().dataSource(ds)
        .cleanDisabled(h2 || !"true".equals(System.getenv("SMG_ORACLE_ALLOW_CLEAN"))).load();
    if (!h2) {
      flyway.clean();
    }
    flyway.migrate();
    jdbc = JdbcClient.create(ds);
  }

  long task() {
    String fp = UUID.randomUUID().toString();
    jdbc.sql("INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, max_attempts) "
        + "VALUES (?, 'EXTRACT', 'READY', 3)").param(fp).update();
    return jdbc.sql("SELECT id FROM analysis_task WHERE compatibility_fingerprint = ?").param(fp).query(Long.class)
        .single();
  }

  /** Marks both slots held by someone else until {@code untilSql}. */
  void holdAll(String untilSql) {
    jdbc.sql("UPDATE api_slot_lease SET holder = 'other', lease_until = " + untilSql).update();
  }

  @Override
  public void close() {
    ds.close();
  }
}
