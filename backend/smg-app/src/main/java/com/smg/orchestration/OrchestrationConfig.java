package com.smg.orchestration;

import org.springframework.context.annotation.Configuration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Wires the task engine (picked up by the com.smg component scan). */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@EnableConfigurationProperties({OrchestrationProperties.class, WorkerProperties.class})
@Import(TaskEngine.class)
public class OrchestrationConfig {
  /** Identifies this process (pid@host) as scheduler holder and worker id prefix. */
  static final String NODE_ID = java.lang.management.ManagementFactory.getRuntimeMXBean().getName();
}
