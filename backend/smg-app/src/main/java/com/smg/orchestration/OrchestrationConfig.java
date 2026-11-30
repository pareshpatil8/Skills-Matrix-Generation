package com.smg.orchestration;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Wires the task engine; registered via META-INF/spring AutoConfiguration.imports (package is outside com.smg.app). */
@AutoConfiguration
@EnableScheduling
@EnableConfigurationProperties(OrchestrationProperties.class)
@Import(TaskEngine.class)
public class OrchestrationConfig {
}
