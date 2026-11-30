package com.smg.app;

import com.smg.security.DeniedHandler;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** RFC 9457 for everything: framework exceptions via the base class, the rest as a generic 500 (no internals leaked). */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {
  private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);
  private final DeniedHandler denied;

  ApiExceptionHandler(DeniedHandler denied) {
    this.denied = denied;
  }

  /** {@code @PreAuthorize} denials surface here, not in the filter chain: same audit and 403 body. */
  @ExceptionHandler(AccessDeniedException.class)
  void denied(HttpServletRequest req, HttpServletResponse res, AccessDeniedException e) throws IOException {
    denied.handle(req, res, e);
  }

  @ExceptionHandler(Exception.class)
  ProblemDetail unexpected(Exception e) {
    LOG.error("Unhandled exception", e);
    return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error");
  }
}
