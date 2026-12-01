package com.smg.evidence;

import com.smg.ai.FallbackRouter;
import com.smg.ai.QwenService;
import com.smg.ai.TriageVerdict;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import com.smg.orchestration.TaskHandler;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * TRIAGE_RECHECK (PR-F020): once the primary is back, re-runs the triage the fallback made for an ANALYZE task that
 * dropped its part (SKIP or LOW_VALUE). If the primary disagrees the part re-enters the pipeline as a primary-only
 * ANALYZE. The primary's verdict is recorded on fallback_recheck; while the primary is down the task waits.
 */
public class TriageRecheckTask implements TaskHandler {
  private static final String PREFIX = "fallback-recheck:";

  private final JdbcClient jdbc;
  private final TaskEngine engine;
  private final QwenService primary;
  private final FallbackRouter router;
  private final EvidenceAnalysisTask analysis;

  public TriageRecheckTask(JdbcClient jdbc, TaskEngine engine, QwenService primary, FallbackRouter router,
      EvidenceAnalysisTask analysis) {
    this.jdbc = jdbc;
    this.engine = engine;
    this.primary = primary;
    this.router = router;
    this.analysis = analysis;
  }

  @Override
  public String taskType() {
    return FallbackRouter.RECHECK_TYPE;
  }

  @Override
  public void run(Lease lease) {
    long flagged = Long.parseLong(lease.fingerprint().substring(PREFIX.length()));
    engine.start(lease);
    long resultId = Long.parseLong(jdbc.sql("SELECT compatibility_fingerprint FROM analysis_task WHERE id = ?")
        .param(flagged).query(String.class).single().split(":")[1]);
    Optional<TriageVerdict> verdict = router.recheck(lease, flagged,
        primary.modelConfigId(EvidenceAnalysisTask.TRIAGE_PROMPT_VERSION, EvidenceAnalysisTask.TRIAGE_SCHEMA_VERSION),
        EvidenceAnalysisTask.triageItem(Part.load(jdbc, resultId)));
    if (verdict.isEmpty()) {
      return; // the primary is down again: waiting, not failed
    }
    boolean reenters = verdict.get() == TriageVerdict.ANALYSE_WITH_PRIMARY;
    if (reenters) {
      analysis.reanalyse(resultId);
    }
    engine.beginValidation(lease);
    engine.complete(lease, "{\"primary\":\"" + verdict.get() + "\",\"reentered\":" + reenters + "}");
  }
}
