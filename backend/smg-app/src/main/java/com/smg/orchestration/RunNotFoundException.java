package com.smg.orchestration;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** No such assessment run (run_control rows are created by run start only). */
public class RunNotFoundException extends ResponseStatusException {
  RunNotFoundException(long runId) {
    super(HttpStatus.NOT_FOUND, "Run " + runId + " not found");
  }
}
