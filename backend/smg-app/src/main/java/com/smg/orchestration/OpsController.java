package com.smg.orchestration;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Ops view of adaptive throttling (PR-F044): live CPU/heap readings against their limits. */
@RestController
class OpsController {
  private final Throttle throttle;

  OpsController(Throttle throttle) {
    this.throttle = throttle;
  }

  @GetMapping("/api/v1/ops/orchestration")
  @PreAuthorize("hasAuthority('CONTROL_JOBS')")
  Throttle.State state() {
    return throttle.check();
  }
}
