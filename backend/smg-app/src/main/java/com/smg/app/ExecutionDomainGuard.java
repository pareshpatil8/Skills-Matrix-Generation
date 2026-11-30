package com.smg.app;

import java.lang.management.ManagementFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** CR-09: one execution domain per schema. Runs after Flyway; any exception here aborts startup. */
@Component
class ExecutionDomainGuard implements ApplicationRunner {
  private final JdbcClient jdbc;
  private final String domainId;

  ExecutionDomainGuard(JdbcClient jdbc, @Value("${smg.execution-domain.id}") String domainId) {
    this.jdbc = jdbc;
    this.domainId = domainId;
  }

  @Override
  public void run(ApplicationArguments args) {
    // Two pods claiming at once: the loser hits the PK, fails startup, and passes on restart.
    jdbc.sql("INSERT INTO execution_domain (id, domain_id, claimed_by) "
            + "SELECT 1, ?, ? FROM dual WHERE NOT EXISTS (SELECT 1 FROM execution_domain)")
        .params(domainId, ManagementFactory.getRuntimeMXBean().getName())
        .update();
    String owner = jdbc.sql("SELECT domain_id FROM execution_domain WHERE id = 1").query(String.class).single();
    if (!owner.equals(domainId)) {
      throw new IllegalStateException("Execution domain '" + owner + "' owns this schema; this deployment is '"
          + domainId + "'. Release the domain via an admin operation before reusing the schema.");
    }
  }
}
