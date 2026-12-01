package com.smg.evidence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.smg.ai.FallbackRouter;
import com.smg.ai.FallbackService;
import com.smg.ai.QwenService;
import com.smg.ai.QwenService.ChatResult;
import com.smg.ai.QwenService.Message;
import com.smg.audit.AuditService;
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

/** ANALYZE: prompt, primary or routed call, validation and one-unit persistence before completion. */
class EvidenceAnalysisTaskTest {
  final EvidenceDb db = new EvidenceDb();
  final TaskEngine engine = EngineFixture.engine(db.ds, Clock.systemUTC());
  final JobService jobs = new JobService(db.ds, db.txm, engine, mock(AuditService.class));
  final QwenService primary = mock(QwenService.class);
  final FallbackRouter router = mock(FallbackRouter.class);
  final FallbackService fallback = mock(FallbackService.class);
  final EvidenceAnalysisTask task = new EvidenceAnalysisTask(db.jdbc, engine, jobs, primary, Optional.empty(),
      Optional.empty(), db.evidence);

  EvidenceAnalysisTaskTest() {
    when(primary.modelConfigId("evidence-1", "finding-1")).thenReturn(db.config);
  }

  @AfterEach
  void close() {
    db.close();
  }

  /** Qwen replies with {@code content} and records its SUCCEEDED attempt like the real adapter. */
  void reply(String content) {
    when(primary.chat(anyLong(), eq(db.config), anyList())).thenAnswer(i -> {
      db.attempt(i.getArgument(0), db.config);
      return new ChatResult(content, "qwen", 1, 1);
    });
  }

  static String findings(ObjectNode... findings) {
    return "{\"findings\":" + List.of(findings) + "}";
  }

  String result(long taskId) {
    return db.jdbc.sql("SELECT state || ' ' || COALESCE(result_json, '-') FROM analysis_task WHERE id = ?")
        .param(taskId).query(String.class).single();
  }

  Lease claim() {
    return engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
  }

  @Test
  void validatesEveryFindingAndCompletesWithCounts() {
    assertThat(task.taskType()).isEqualTo("ANALYZE");
    reply(findings(db.finding(), db.finding(), db.finding().put("claimType", "MAGIC"), db.finding().put("x", 1)));
    task.submit(7, "x1");
    Lease lease = claim();
    assertThat(lease.fingerprint()).isEqualTo("analyze:" + db.result + ":" + db.config + ":1.0.0");
    task.run(lease);
    assertThat(result(lease.taskId())).isEqualTo("SUCCEEDED {\"accepted\":1,\"reused\":1,\"quarantined\":2}");
    assertThat(db.count("technical_observation")).isOne();
    assertThat(db.jdbc.sql("SELECT reason FROM quarantined_finding ORDER BY id").query(String.class).list())
        .containsExactly("CLAIM_TYPE_UNKNOWN", "SCHEMA_INVALID");
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM quarantined_finding q JOIN task_attempt a ON a.id = q.attempt_id "
        + "WHERE a.task_id = ?").param(lease.taskId()).query(Long.class).single()).isEqualTo(2);
    assertThat(db.count("claim_validation")).isEqualTo(3);
  }

  @Test
  void anAnalysedInputIsAttachedAndNeverSentToQwenAgain() {
    reply(findings(db.finding()));
    task.submit(7, "x1");
    task.submit(8, "x1");
    task.submit(9, "other-extractor");
    task.run(claim());
    task.submit(10, "x1");
    assertThat(engine.claimNext("w", Duration.ofMinutes(5))).isEmpty();
    verify(primary, times(1)).chat(anyLong(), anyLong(), anyList());
    assertThat(db.count("analysis_task")).isEqualTo(2); // the seed task and one ANALYZE
    assertThat(db.count("task_subscriber")).isEqualTo(3);
  }

  @Test
  void aReplyThatIsNotTheEnvelopeIsQuarantined() {
    reply("Sure! Here is my analysis.");
    task.submit(7, "x1");
    Lease lease = claim();
    task.run(lease);
    assertThat(result(lease.taskId())).isEqualTo("SUCCEEDED {\"accepted\":0,\"reused\":0,\"quarantined\":1}");
    assertThat(db.jdbc.sql("SELECT reason || ' ' || finding_json FROM quarantined_finding").query(String.class)
        .single()).isEqualTo("SCHEMA_INVALID {}");
  }

  @Test
  void aDeferredRouteWritesNothingAndLeavesTheTaskUnfinished() {
    EvidenceAnalysisTask routed = new EvidenceAnalysisTask(db.jdbc, engine, jobs, primary, Optional.of(router),
        Optional.of(fallback), db.evidence);
    when(fallback.modelConfigId("evidence-1", "finding-1")).thenReturn(77L);
    routed.submit(7, "x1");
    Lease lease = claim();
    when(router.semantic(eq(lease), eq(db.config), eq(77L), anyList(), eq("{\"extractionResult\":" + db.result + "}")))
        .thenReturn(Optional.empty());
    routed.run(lease);
    assertThat(result(lease.taskId())).isEqualTo("RUNNING -");
    assertThat(db.count("technical_observation") + db.count("quarantined_finding")).isZero();
    verify(primary, never()).chat(anyLong(), anyLong(), anyList());
  }

  @Test
  void aRoutedReplyIsRecordedUnderTheModelThatAnswered() {
    EvidenceAnalysisTask routed = new EvidenceAnalysisTask(db.jdbc, engine, jobs, primary, Optional.of(router),
        Optional.of(fallback), db.evidence);
    long fallbackConfig = db.insert("INSERT INTO model_config_version (model_identifier, endpoint_ref, prompt_version, "
        + "schema_version, transport) VALUES ('cpu', 'https://f', 'evidence-1', 'finding-1', 'HTTPS')");
    when(fallback.modelConfigId("evidence-1", "finding-1")).thenReturn(fallbackConfig);
    routed.submit(7, "x1");
    Lease lease = claim();
    when(router.semantic(eq(lease), eq(db.config), eq(fallbackConfig), anyList(), anyStringJson())).thenAnswer(i -> {
      db.attempt(lease.taskId(), fallbackConfig);
      return Optional.of(new ChatResult(findings(db.finding()), "cpu", null, null));
    });
    routed.run(lease);
    assertThat(result(lease.taskId())).startsWith("SUCCEEDED {\"accepted\":1");
    assertThat(db.jdbc.sql("SELECT model_config_id FROM technical_observation").query(Long.class).single())
        .isEqualTo(fallbackConfig);
  }

  static String anyStringJson() {
    return org.mockito.ArgumentMatchers.startsWith("{\"extractionResult\":");
  }

  @Test
  void promptCarriesContractFactsCompetenciesAndNumberedLines() {
    List<Message> prompt = task.prompt(db.part());
    assertThat(prompt).extracting(Message::role).containsExactly("system", "user");
    assertThat(prompt.get(0).content()).isEqualTo(EvidenceAnalysisTask.SYSTEM)
        .contains("KAFKA_MANUAL_COMMIT, PARAMETERIZED_SQL, SQL_STRING_CONCATENATION, UNIT_TEST_ADDED");
    assertThat(prompt.get(1).content()).startsWith("objectVersionId " + db.version + "\nfacts {\"files\"")
        .contains("\ncompetencies\ntaxonomyVersionId " + db.taxonomy + " competencyId " + db.competency
            + " JAVA_DATA Java data access\nfile ")
        .contains("file " + EvidenceDb.SOURCE + "\n1  class Repo {\n2 +  String q")
        .endsWith("file " + EvidenceDb.TEST + "\n1 +@Test\n2 +void works() {}\n3 +}\n");
  }
}
