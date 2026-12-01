package com.smg.ai;

import com.smg.orchestration.TaskEngine;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Wires the CPU fallback and its router when both smg.ai.fallback.base-url and smg.ai.qwen.base-url are set. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "smg.ai", name = {"fallback.base-url", "qwen.base-url"})
@EnableConfigurationProperties(FallbackProperties.class)
class FallbackConfig {
  @Bean
  FallbackService fallbackService(FallbackProperties props,
      @Value("${smg.ai.fallback.api-key:${SMG_FALLBACK_API_KEY:}}") String apiKey, DataSource ds) {
    JdbcClient jdbc = JdbcClient.create(ds);
    return new FallbackService(props, apiKey, jdbc, Clock.systemUTC(), new FallbackQualifications(jdbc),
        new FallbackRecheck(jdbc));
  }

  @Bean
  FallbackRouter fallbackRouter(QwenService primary, FallbackService fallback, TaskEngine engine,
      FallbackProperties props, DataSource ds) {
    return new FallbackRouter(primary, fallback, engine, new FallbackRecheck(JdbcClient.create(ds)), props,
        Clock.systemUTC());
  }
}
