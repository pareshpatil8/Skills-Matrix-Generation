package com.smg.ai;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** AI health: transport (HTTP shows "HTTP (plaintext)"), breaker state, slots in use, last latency. No secrets. */
@RestController
@ConditionalOnProperty(prefix = "smg.ai.qwen", name = "base-url")
class AiHealthController {
  private final QwenService qwen;

  AiHealthController(QwenService qwen) {
    this.qwen = qwen;
  }

  @GetMapping("/api/v1/ai/health")
  @PreAuthorize("hasAnyAuthority('MANAGE_AI_CONFIG', 'VIEW_ASSESSMENTS')")
  QwenService.Health health() {
    return qwen.health();
  }
}
