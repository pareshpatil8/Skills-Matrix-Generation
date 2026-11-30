package com.smg.ai;

import com.smg.audit.AuditService;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/** Wires the Qwen adapter when smg.ai.qwen.base-url is set. Plaintext HTTP: startup WARN and audit event (D-06). */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "smg.ai.qwen", name = "base-url")
@EnableConfigurationProperties(QwenProperties.class)
class AiConfig {
  private static final Logger log = LoggerFactory.getLogger(AiConfig.class);

  @Bean
  QwenService qwenService(QwenProperties props, @Value("${smg.ai.qwen.api-key:${SMG_QWEN_API_KEY:}}") String apiKey,
      DataSource ds, PlatformTransactionManager txManager, AuditService audit) {
    if (props.plaintext()) {
      log.warn("Qwen transport is HTTP (plaintext): prompts, source snippets and the API key cross the network "
          + "unencrypted (D-06 risk exception)");
      audit.record(AuditService.Category.CONFIG, "AI_TRANSPORT_PLAINTEXT", AuditService.Outcome.SUCCESS, null,
          "AI_ENDPOINT", props.baseUrl(), "smg.ai.qwen.allow-plaintext-http=true");
    }
    return new QwenService(props, apiKey, ds, txManager);
  }
}
