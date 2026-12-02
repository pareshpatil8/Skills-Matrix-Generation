package com.smg.extract;

import com.smg.assessment.ScopeFreezer;
import com.smg.evidence.EvidenceAnalysisTask;
import com.smg.evidence.SonarEvidence;
import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import com.smg.orchestration.TaskHandler;
import com.smg.orchestration.TaskSpec;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Extracts every attributed MR version not yet extracted under the current extractor version, one transaction per
 * version, so a crashed attempt continues where it stopped, then derives the deterministic Sonar observations. The result is the run's eligibility statistics.
 * It first freezes a dynamic developer scope: collection and attribution, its dependencies, are done by then.
 */
@Component
public class ExtractionTask implements TaskHandler {
  public static final String TASK_TYPE = "EXTRACT";
  private static final int CHUNK = 100;

  private final JdbcClient jdbc;
  private final Extractor extractor;
  private final TransactionTemplate tx;
  private final TaskEngine engine;
  private final JobService jobs;
  private final Optional<EvidenceAnalysisTask> analysis;
  private final ScopeFreezer freezer;
  private final SonarEvidence sonar;

  ExtractionTask(JdbcClient jdbc, Extractor extractor, PlatformTransactionManager txManager, TaskEngine engine,
      JobService jobs, Optional<EvidenceAnalysisTask> analysis, ScopeFreezer freezer, SonarEvidence sonar) {
    this.jdbc = jdbc;
    this.extractor = extractor;
    this.tx = new TransactionTemplate(txManager);
    this.engine = engine;
    this.jobs = jobs;
    this.analysis = analysis;
    this.freezer = freezer;
    this.sonar = sonar;
  }

  /** Subscribes the run to extraction, started once the given attribution tasks are done. */
  public long submit(long runId, Set<Long> attributionTasks) {
    return jobs.submitOrAttach(runId, new TaskSpec(TASK_TYPE, "extract:" + runId, 0, attributionTasks)).taskId();
  }

  @Override
  public String taskType() {
    return TASK_TYPE;
  }

  @Override
  public void run(Lease lease) {
    long runId = Long.parseLong(lease.fingerprint().substring("extract:".length()));
    engine.start(lease);
    freezer.freezeContributors(runId);
    ExtractionStats stats = new ExtractionStats();
    List<Long> extracted = new ArrayList<>();
    for (List<Long> ids = pending(); !ids.isEmpty(); ids = pending()) {
      for (long id : ids) { // the worker's timer heartbeats the lease
        tx.execute(s -> extractor.extract(id)).forEach(stats::add);
        extracted.add(id);
      }
    }
    sonar.observe(); // deterministic Sonar observations, no Qwen
    // hand-off: AI analysis of the AI_ELIGIBLE parts this run extracted, when Qwen is configured
    analysis.ifPresent(a -> a.submit(runId, extractor.version(), extracted));
    engine.beginValidation(lease);
    engine.complete(lease, stats.json());
  }

  private List<Long> pending() {
    return jdbc.sql("SELECT v.id FROM source_object_version v JOIN source_object o ON o.id = v.source_object_id "
        + "WHERE o.object_type = 'MERGE_REQUEST' AND EXISTS (SELECT 1 FROM attribution_state a WHERE "
        + "a.object_version_id = v.id) AND NOT EXISTS (SELECT 1 FROM extraction_result r WHERE r.object_version_id = v.id "
        + "AND r.extractor_version = ?) ORDER BY v.id FETCH FIRST " + CHUNK + " ROWS ONLY")
        .param(extractor.version()).query(Long.class).list();
  }
}
