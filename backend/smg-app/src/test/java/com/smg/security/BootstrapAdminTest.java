package com.smg.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.smg.audit.AuditService;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class BootstrapAdminTest {
  final UserService users = mock(UserService.class);
  final AuditService audit = mock(AuditService.class);
  final Logger log = (Logger) LoggerFactory.getLogger(BootstrapAdmin.class);
  final ListAppender<ILoggingEvent> logs = new ListAppender<>();

  @BeforeEach
  void capture() {
    logs.start();
    log.addAppender(logs);
  }

  @AfterEach
  void release() {
    log.detachAppender(logs);
  }

  List<String> messages() {
    return logs.list.stream().map(e -> e.getLevel() + " " + e.getFormattedMessage()).toList();
  }

  @Test
  void existingUsersMeanNothingToDo() {
    when(users.count()).thenReturn(1L);
    new BootstrapAdmin(users, audit, "", "", true).run(null);
    verify(users, never()).create(anyString(), anyString(), anyString(), anyList(), any());
    verifyNoInteractions(audit);
    assertThat(logs.list).isEmpty();
  }

  @Test
  void createsAuditsAndLogsWithoutPassword() {
    new BootstrapAdmin(users, audit, "Root", "Pw-Never-Logged-1", true).run(null);
    verify(users).create("Root", "Bootstrap administrator", "Pw-Never-Logged-1", List.of("SECURITY_ADMIN"), null);
    verify(audit).record(AuditService.Category.SECURITY, "BOOTSTRAP_ADMIN", AuditService.Outcome.SUCCESS, null, "USER",
        "root", null);
    assertThat(messages()).containsExactly("INFO Bootstrap administrator created");
  }

  @Test
  void missingCredentialsFailWhenRequired() {
    assertThatThrownBy(() -> new BootstrapAdmin(users, audit, " ", "Pw-1", true).run(null))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("SMG_BOOTSTRAP_ADMIN_USERNAME");
    assertThatThrownBy(() -> new BootstrapAdmin(users, audit, "root", "", true).run(null))
        .isInstanceOf(IllegalStateException.class);
    verify(users, never()).create(anyString(), anyString(), anyString(), anyList(), any());
  }

  @Test
  void missingCredentialsWarnWhenOptional() {
    new BootstrapAdmin(users, audit, "root", "", false).run(null);
    verify(users, never()).create(anyString(), anyString(), anyString(), anyList(), any());
    verifyNoInteractions(audit);
    assertThat(messages()).containsExactly(
        "WARN No users exist and no bootstrap administrator is configured; nobody can log in");
  }
}
