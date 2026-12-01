package com.smg.security;

import com.smg.audit.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.stereotype.Component;

/** Every 403 (missing permission or CSRF failure) is audited, then answered with a generic problem body; anonymous ones are throttled. */
@Component
public class DeniedHandler implements AccessDeniedHandler {
  private final AuditService audit;
  private final ClientThrottle throttle;

  DeniedHandler(AuditService audit, ClientThrottle throttle) {
    this.audit = audit;
    this.throttle = throttle;
  }

  @Override
  public void handle(HttpServletRequest req, HttpServletResponse res, AccessDeniedException e) throws IOException {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth == null && !throttle.allow(req)) { // anonymous (CSRF failures): per-client budget
      SecurityConfig.problem(res, 429, "Too Many Requests", "Too many requests");
      return;
    }
    audit.record(AuditService.Category.SECURITY, "ACCESS_DENIED", AuditService.Outcome.DENIED,
        auth == null ? null : auth.getName(), "HTTP", req.getMethod() + " " + req.getRequestURI(),
        e instanceof CsrfException ? "csrf" : "permission");
    SecurityConfig.problem(res, 403, "Forbidden", "Access denied");
  }
}
