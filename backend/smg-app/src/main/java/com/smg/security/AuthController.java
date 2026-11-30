package com.smg.security;

import static com.smg.audit.AuditService.Category.SECURITY;
import static com.smg.audit.AuditService.Outcome.FAILURE;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
class AuthController {
  record LoginRequest(@NotBlank @Size(max = 100) String username, @NotBlank @Size(max = 128) String password) {
    @Override
    public String toString() { // request bodies are DEBUG-logged by Spring MVC
      return "LoginRequest[username=" + username + ", password=[PROTECTED]]";
    }
  }

  record Me(String username, String displayName, List<String> permissions) {}

  private final AuthenticationManager authManager;
  private final SessionAuthenticationStrategy sessionStrategy;
  private final SecurityContextRepository contextRepository;
  private final UserService users;
  private final AuditService audit;

  AuthController(AuthenticationManager authManager, SessionAuthenticationStrategy sessionStrategy,
      SecurityContextRepository contextRepository, UserService users, AuditService audit) {
    this.authManager = authManager;
    this.sessionStrategy = sessionStrategy;
    this.contextRepository = contextRepository;
    this.users = users;
    this.audit = audit;
  }

  /** Every failure (unknown user, bad password, locked, disabled) gets the same 401 body: no username enumeration. */
  @PostMapping("/login")
  @SecurityRequirements
  ResponseEntity<?> login(@Valid @RequestBody LoginRequest body, HttpServletRequest req, HttpServletResponse res) {
    String username = body.username().toLowerCase(Locale.ROOT);
    Authentication auth;
    try {
      auth = authManager.authenticate(UsernamePasswordAuthenticationToken.unauthenticated(username, body.password()));
    } catch (BadCredentialsException e) {
      audit.record(SECURITY, "LOGIN", FAILURE, username, "USER", username, "bad credentials");
      if (users.loginFailed(username)) {
        audit.record(SECURITY, "ACCOUNT_LOCKED", SUCCESS, username, "USER", username, "too many failed logins");
      }
      return failed();
    } catch (AuthenticationException e) {
      audit.record(SECURITY, "LOGIN", FAILURE, username, "USER", username, e.getClass().getSimpleName());
      return failed();
    }
    users.loginSucceeded(username);
    SecurityContext context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(auth);
    sessionStrategy.onAuthentication(auth, req, res);
    contextRepository.saveContext(context, req, res);
    ((CsrfToken) req.getAttribute(CsrfToken.class.getName())).getToken(); // send the rotated XSRF-TOKEN now
    audit.record(SECURITY, "LOGIN", SUCCESS, username, "USER", username, null);
    return ResponseEntity.ok(me(auth));
  }

  @PostMapping("/logout")
  ResponseEntity<Void> logout(Authentication auth, HttpServletRequest req, HttpServletResponse res) {
    audit.record(SECURITY, "LOGOUT", SUCCESS, auth.getName(), "USER", auth.getName(), null);
    new SecurityContextLogoutHandler().logout(req, res, auth);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/me")
  Me me(Authentication auth) {
    return new Me(auth.getName(), users.displayName(auth.getName()),
        auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).filter(a -> !a.startsWith("FACTOR_")) // MFA markers
            .sorted().toList());
  }

  private static ResponseEntity<ProblemDetail> failed() {
    return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
        .body(ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, "Authentication failed"));
  }
}
