package com.smg.app;

import org.springframework.boot.info.BuildProperties;
import org.springframework.core.env.Environment;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/system")
class SystemController {
  record SystemInfo(String version, String profile, String executionDomainId) {}

  private final SystemInfo info;

  SystemController(BuildProperties build, Environment env, @Value("${smg.execution-domain.id}") String domainId) {
    this.info = new SystemInfo(build.getVersion(), String.join(",", env.getActiveProfiles()), domainId);
  }

  @GetMapping("/info")
  SystemInfo info() {
    return info;
  }
}
