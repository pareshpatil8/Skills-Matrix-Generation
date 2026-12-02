package com.smg.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.smg.audit.AuditService;
import com.smg.evidence.EvidenceAnalysisTask;
import com.smg.evidence.Reassessment;
import com.smg.evidence.TriageRecheckTask;
import com.smg.orchestration.TaskEngine;
import com.smg.source.CredentialService;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;

/** The fallback loads only when both it and the primary are configured; bad settings fail startup. */
class FallbackConfigTest {
  final AiDb db = new AiDb();

  ApplicationContextRunner runner() {
    return new ApplicationContextRunner().withUserConfiguration(AiConfig.class, FallbackConfig.class)
        .withBean(AuditService.class, () -> mock(AuditService.class)).withBean(DataSource.class, () -> db.ds)
        .withBean(EvidenceAnalysisTask.class, () -> mock(EvidenceAnalysisTask.class))
        .withBean(PlatformTransactionManager.class, () -> db.tx)
        .withBean(CredentialService.class, () -> mock(CredentialService.class))
        .withBean(TaskEngine.class, () -> com.smg.orchestration.EngineFixture.engine(db.ds, java.time.Clock.systemUTC()));
  }

  @Test
  void wiredWhenBothAreConfigured() {
    runner().withPropertyValues("smg.ai.qwen.base-url=https://qwen.example", "smg.ai.qwen.model=m",
        "smg.ai.fallback.base-url=http://localhost:8081", "smg.ai.fallback.model=tiny", "smg.ai.fallback.api-key=k")
        .run(ctx -> {
          assertThat(ctx).hasNotFailed();
          assertThat(ctx.getBean(FallbackService.class).authority())
              .isEqualTo(FallbackProperties.Authority.TRIAGE_ONLY);
          assertThat(ctx.getBean(FallbackRouter.class).requeueRechecks()).isZero();
          assertThat(ctx.getBean(TriageRecheckTask.class).taskType()).isEqualTo("TRIAGE_RECHECK");
          assertThat(ctx.getBean(Reassessment.class).enqueue()).isZero();
        });
    db.close();
  }

  @Test
  void notWiredWithoutTheFallbackOrWithoutThePrimary() {
    runner().withPropertyValues("smg.ai.qwen.base-url=https://qwen.example", "smg.ai.qwen.model=m")
        .run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean(FallbackService.class));
    runner().withPropertyValues("smg.ai.fallback.base-url=http://localhost:8081", "smg.ai.fallback.model=tiny")
        .run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean(FallbackRouter.class));
    db.close();
  }

  @Test
  void semanticQualifiedWithoutARecordFailsStartup() {
    runner().withPropertyValues("smg.ai.qwen.base-url=https://qwen.example", "smg.ai.qwen.model=m",
        "smg.ai.fallback.base-url=http://localhost:8081", "smg.ai.fallback.model=tiny",
        "smg.ai.fallback.authority=SEMANTIC_QUALIFIED").run(ctx -> {
          assertThat(ctx).hasFailed();
          assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining("fallback_qualification");
        });
    db.close();
  }
}
