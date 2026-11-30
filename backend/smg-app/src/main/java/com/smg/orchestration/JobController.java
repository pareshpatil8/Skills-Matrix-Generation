package com.smg.orchestration;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** PR-F015 job controls. Denials are audited by the shared 403 handler, outcomes by {@link JobService}. */
@RestController
@RequestMapping("/api/v1/jobs/runs/{runId}")
@PreAuthorize("hasAuthority('CONTROL_JOBS')")
class JobController {
  record Result(int tasks) {}

  record Priority(@Min(-1000) @Max(1000) int value) {}

  private final JobService jobs;

  JobController(JobService jobs) {
    this.jobs = jobs;
  }

  @PostMapping("/pause")
  Result pause(@PathVariable("runId") @Min(1) long runId, Authentication auth) {
    return new Result(jobs.pause(runId, auth.getName()));
  }

  @PostMapping("/resume")
  Result resume(@PathVariable("runId") @Min(1) long runId, Authentication auth) {
    return new Result(jobs.resume(runId, auth.getName()));
  }

  @PostMapping("/cancel")
  Result cancel(@PathVariable("runId") @Min(1) long runId, Authentication auth) {
    return new Result(jobs.cancel(runId, auth.getName()));
  }

  @PostMapping("/retry")
  Result retry(@PathVariable("runId") @Min(1) long runId, Authentication auth) {
    return new Result(jobs.retry(runId, auth.getName()));
  }

  @PutMapping("/priority")
  Result priority(@PathVariable("runId") @Min(1) long runId, @Valid @RequestBody Priority body, Authentication auth) {
    return new Result(jobs.reprioritize(runId, body.value(), auth.getName()));
  }
}
