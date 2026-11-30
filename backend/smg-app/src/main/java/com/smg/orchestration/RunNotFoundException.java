package com.smg.orchestration;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** The run has no tasks registered with the orchestrator. */
public class RunNotFoundException extends ResponseStatusException {
  RunNotFoundException(long runId) {
    super(HttpStatus.NOT_FOUND, "Run " + runId + " not found");
  }
}
