package com.smg.ai;

import com.smg.evidence.EvidenceAnalysisTask;
import com.smg.evidence.ReassessProperties;
import com.smg.evidence.Reassessment;
import com.smg.evidence.TriageRecheckTask;
import com.smg.orchestration.TaskEngine;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Wires the CPU fallback, its router, the TRIAGE_RECHECK handler and the reassessment when both base urls are set. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "smg.ai", name = {"fallback.base-url", "qwen.base-url"})
@EnableConfigurationProperties({FallbackProperties.class, ReassessProperties.class})
class FallbackConfig {
  @Bean
  FallbackService fallbackService(FallbackProperties props,
      @Value("${smg.ai.fallback.api-key:${SMG_FALLBACK_API_KEY:}}") String apiKey, AiConfigResolver config,
      DataSource ds) {
    JdbcClient jdbc = JdbcClient.create(ds);
    return new FallbackService(props, config, apiKey, jdbc, Clock.systemUTC(), new FallbackQualifications(jdbc),
        new FallbackRecheck(jdbc));
  }

  @Bean
  FallbackRouter fallbackRouter(QwenService primary, FallbackService fallback, TaskEngine engine,
      FallbackProperties props, DataSource ds) {
    return new FallbackRouter(primary, fallback, engine, new FallbackRecheck(JdbcClient.create(ds)), props,
        Clock.systemUTC());
  }

  @Bean
  TriageRecheckTask triageRecheckTask(DataSource ds, TaskEngine engine, QwenService primary, FallbackRouter router,
      EvidenceAnalysisTask analysis) {
    return new TriageRecheckTask(JdbcClient.create(ds), engine, primary, router, analysis);
  }

  @Bean
  Reassessment reassessment(DataSource ds, QwenService primary, EvidenceAnalysisTask analysis,
      ReassessProperties rule) {
    return new Reassessment(JdbcClient.create(ds), primary, analysis, rule);
  }
}
