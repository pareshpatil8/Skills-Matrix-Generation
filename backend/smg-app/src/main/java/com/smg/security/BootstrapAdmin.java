package com.smg.security;

import com.smg.audit.AuditService;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * First start with no users: create the administrator from SMG_BOOTSTRAP_ADMIN_USERNAME / _PASSWORD (required in
 * prod, policy-checked). Never logs the password. A second pod racing here fails on the unique username and restarts.
 */
@Component
class BootstrapAdmin implements ApplicationRunner {
  private static final Logger LOG = LoggerFactory.getLogger(BootstrapAdmin.class);
  static final String ROLE = "SECURITY_ADMIN";

  private final UserService users;
  private final AuditService audit;
  private final String username;
  private final String password;
  private final boolean required;

  BootstrapAdmin(UserService users, AuditService audit, @Value("${smg.bootstrap.admin.username:}") String username,
      @Value("${smg.bootstrap.admin.password:}") String password,
      @Value("${smg.bootstrap.admin.required:false}") boolean required) {
    this.users = users;
    this.audit = audit;
    this.username = username;
    this.password = password;
    this.required = required;
  }

  @Override
  public void run(ApplicationArguments args) {
    if (users.count() > 0) {
      return;
    }
    if (username.isBlank() || password.isBlank()) {
      if (required) {
        throw new IllegalStateException("No users exist: set SMG_BOOTSTRAP_ADMIN_USERNAME and SMG_BOOTSTRAP_ADMIN_PASSWORD");
      }
      LOG.warn("No users exist and no bootstrap administrator is configured; nobody can log in");
      return;
    }
    users.create(username, "Bootstrap administrator", password, List.of(ROLE), null);
    audit.record(AuditService.Category.SECURITY, "BOOTSTRAP_ADMIN", AuditService.Outcome.SUCCESS, null, "USER",
        username.toLowerCase(Locale.ROOT), null);
    LOG.info("Bootstrap administrator created");
  }
}
