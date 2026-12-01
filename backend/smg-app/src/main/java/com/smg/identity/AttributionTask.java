package com.smg.identity;

import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import com.smg.orchestration.TaskHandler;
import com.smg.orchestration.TaskSpec;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Attributes every not-yet-attributed source version, one transaction per version. attribution_state is the resume
 * point, so a crashed attempt simply continues where it stopped.
 */
@Component
public class AttributionTask implements TaskHandler {
  public static final String TASK_TYPE = "IDENTITY_ATTRIBUTE";
  private static final int CHUNK = 100;

  private final JdbcClient jdbc;
  private final Attribution attribution;
  private final TransactionTemplate tx;
  private final TaskEngine engine;
  private final JobService jobs;

  AttributionTask(JdbcClient jdbc, Attribution attribution, PlatformTransactionManager txManager, TaskEngine engine,
      JobService jobs) {
    this.jdbc = jdbc;
    this.attribution = attribution;
    this.tx = new TransactionTemplate(txManager);
    this.engine = engine;
    this.jobs = jobs;
  }

  /** Subscribes the run to attribution, started once the given collection tasks are done. */
  public long submit(long runId, Set<Long> collectionTasks) {
    return jobs.submitOrAttach(runId, new TaskSpec(TASK_TYPE, "identity:" + runId, 0, collectionTasks)).taskId();
  }

  @Override
  public String taskType() {
    return TASK_TYPE;
  }

  @Override
  public void run(Lease lease) {
    engine.start(lease);
    int links = 0;
    for (List<Long> ids = pending(); !ids.isEmpty(); ids = pending()) {
      for (long id : ids) { // the worker's timer heartbeats the lease
        links += tx.execute(s -> attribution.attribute(id));
      }
    }
    engine.beginValidation(lease);
    engine.complete(lease, "{\"links\":" + links + "}");
  }

  private List<Long> pending() {
    return jdbc.sql("SELECT v.id FROM source_object_version v WHERE NOT EXISTS (SELECT 1 FROM attribution_state s "
        + "WHERE s.object_version_id = v.id) ORDER BY v.id FETCH FIRST " + CHUNK + " ROWS ONLY").query(Long.class).list();
  }
}
