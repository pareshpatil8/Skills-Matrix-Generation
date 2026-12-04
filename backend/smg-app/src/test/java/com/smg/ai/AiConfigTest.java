package com.smg.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.smg.audit.AuditService;
import com.smg.source.CredentialService;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;

/** D-06 startup rules: missing flag fails startup; plaintext HTTP warns and audits; nothing configured = no adapter. */
class AiConfigTest {
  final AuditService audit = mock(AuditService.class);
  final AiDb db = new AiDb(); // QwenService checks the slot rows at startup
  final DataSource ds = db.ds;
  final PlatformTransactionManager tx = mock(PlatformTransactionManager.class);

  ApplicationContextRunner runner() {
    return new ApplicationContextRunner().withUserConfiguration(AiConfig.class)
        .withBean(AuditService.class, () -> audit).withBean(DataSource.class, () -> ds)
        .withBean(PlatformTransactionManager.class, () -> tx)
        .withBean(CredentialService.class, () -> mock(CredentialService.class));
  }

  @AfterEach
  void close() {
    db.close();
  }

  @Test
  void plaintextWithoutTheFlagFailsStartupWithAClearMessage() {
    runner().withPropertyValues("smg.ai.qwen.base-url=http://qwen.example", "smg.ai.qwen.model=m").run(ctx -> {
      assertThat(ctx).hasFailed();
      assertThat(ctx.getStartupFailure()).rootCause().hasMessage(QwenProperties.PLAINTEXT_REFUSED);
    });
  }

  @Test
  void notConfiguredMeansNoAdapter() {
    runner().run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean(QwenService.class));
  }

  @Test
  void plaintextHttpWarnsAndAuditsWithoutTheKey() {
    try (LogCapture logs = new LogCapture()) {
      runner().withPropertyValues("smg.ai.qwen.base-url=http://qwen.example/", "smg.ai.qwen.model=m",
          "smg.ai.qwen.allow-plaintext-http=true", "smg.ai.qwen.api-key=sk-SECRET").run(ctx -> assertThat(ctx.getBean(QwenService.class)).isNotNull());
      assertThat(logs.text()).contains("WARN Qwen transport is HTTP (plaintext)").doesNotContain("sk-SECRET");
    }
    verify(audit).record(AuditService.Category.CONFIG, "AI_TRANSPORT_PLAINTEXT", AuditService.Outcome.SUCCESS, null,
        "AI_ENDPOINT", "http://qwen.example", "smg.ai.qwen.allow-plaintext-http=true");
  }

  @Test
  void httpsNeitherWarnsNorAudits() {
    try (LogCapture logs = new LogCapture()) {
      runner().withPropertyValues("smg.ai.qwen.base-url=https://qwen.example", "smg.ai.qwen.model=m")
          .run(ctx -> assertThat(ctx.getBean(QwenService.class)).isNotNull());
      assertThat(logs.text()).doesNotContain("plaintext");
    }
    verifyNoInteractions(audit);
  }

  @Test
  void theResolverBeanIsWiredOverThePropertiesWithTheConfiguredKey() {
    runner().withPropertyValues("smg.ai.qwen.base-url=https://qwen.example", "smg.ai.qwen.model=m",
        "smg.ai.qwen.api-key=sk-prop").run(ctx -> {
          assertThat(ctx.getBean(QwenService.class)).isNotNull();
          assertThat(ctx.getBean(AiConfigResolver.class)).isNotNull();
        });
  }
}
