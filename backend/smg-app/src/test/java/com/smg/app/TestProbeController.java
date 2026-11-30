package com.smg.app;

import io.swagger.v3.oas.annotations.Hidden;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.MDC;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Test-only endpoints that trigger the cross-cutting paths; hidden from the exported spec. */
@Hidden
@RestController
class TestProbeController {
  record Body(@NotBlank String name) {}

  @GetMapping("/probe/boom")
  String boom() {
    throw new IllegalStateException("secret internals");
  }

  @PostMapping("/probe/validate")
  String validate(@Valid @RequestBody Body body) {
    return body.name();
  }

  @GetMapping("/probe/mdc")
  String mdc() {
    return MDC.get("requestId");
  }
}
