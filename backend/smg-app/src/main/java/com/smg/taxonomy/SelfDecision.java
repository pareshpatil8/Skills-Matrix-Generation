package com.smg.taxonomy;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Four-eyes refusal (403). Thrown before any write, so its DENIED audit row is committed (noRollbackFor). */
final class SelfDecision extends ResponseStatusException {
  SelfDecision(String reason) {
    super(HttpStatus.FORBIDDEN, reason);
  }
}
