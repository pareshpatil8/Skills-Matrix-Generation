package com.smg.orchestration;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Targeted refresh (PR-F013). Denials are audited by the shared 403 handler, outcomes by {@link RefreshService}. */
@RestController
@RequestMapping("/api/v1/jobs")
class RefreshController {
  record Request(@Min(1) long runId, @Min(1) Long endpointId, Set<@Min(1) Long> projectIds) {
    Request {
      projectIds = projectIds == null ? Set.of() : Set.copyOf(projectIds);
    }
  }

  record Result(List<Long> taskIds) {}

  private final RefreshService refresh;

  RefreshController(RefreshService refresh) {
    this.refresh = refresh;
  }

  @PostMapping("/refresh")
  @PreAuthorize("hasAuthority('RUN_ASSESSMENT')")
  Result refresh(@Valid @RequestBody Request request, Authentication auth) {
    try {
      return new Result(refresh.refresh(request.runId(), request.endpointId(), request.projectIds(), auth.getName()));
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
    }
  }
}
