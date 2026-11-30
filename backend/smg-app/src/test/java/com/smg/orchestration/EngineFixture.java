package com.smg.orchestration;

import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** Task engine on a test clock, for tests outside this package. */
public final class EngineFixture {
  public static TaskEngine engine(DataSource ds, Clock clock) {
    return new TaskEngine(ds, new DataSourceTransactionManager(ds), TestDb.PROPS, clock);
  }

  private EngineFixture() {
  }
}
