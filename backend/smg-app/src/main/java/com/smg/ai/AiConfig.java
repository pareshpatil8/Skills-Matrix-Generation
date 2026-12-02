package com.smg.ai;

import com.smg.audit.AuditService;
import com.smg.source.CredentialService;
import java.time.Clock;
import java.time.Duration;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/** Wires the Qwen adapter when smg.ai.qwen.base-url is set. Plaintext HTTP: startup WARN and audit event (D-06). */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "smg.ai.qwen", name = "base-url")
@EnableConfigurationProperties(QwenProperties.class)
class AiConfig {
  private static final Logger log = LoggerFactory.getLogger(AiConfig.class);

  /** Saved ai_config_version rows over these properties; the alias secret comes from the credential store. */
  @Bean
  AiConfigResolver aiConfigResolver(QwenProperties props,
      @Value("${smg.ai.qwen.api-key:${SMG_QWEN_API_KEY:}}") String apiKey, ObjectProvider<FallbackProperties> fallback,
      ObjectProvider<CredentialService> credentials, DataSource ds, AuditService audit,
      @Value("${smg.ai.config-refresh-seconds:30}") long refreshSeconds) {
    return AiConfigResolver.of(props, apiKey, fallback.getIfAvailable(), JdbcClient.create(ds),
        credentials.getObject()::secret, audit, Clock.systemUTC(), Duration.ofSeconds(refreshSeconds));
  }

  @Bean
  QwenService qwenService(QwenProperties props, AiConfigResolver config, DataSource ds,
      PlatformTransactionManager txManager, AuditService audit) {
    if (props.plaintext()) {
      log.warn("Qwen transport is HTTP (plaintext): prompts, source snippets and the API key cross the network "
          + "unencrypted (D-06 risk exception)");
      audit.record(AuditService.Category.CONFIG, "AI_TRANSPORT_PLAINTEXT", AuditService.Outcome.SUCCESS, null,
          "AI_ENDPOINT", props.baseUrl(), "smg.ai.qwen.allow-plaintext-http=true");
    }
    return new QwenService(props, config, ds, txManager, Clock.systemUTC(), Sleeper.REAL, Math::random);
  }
}
