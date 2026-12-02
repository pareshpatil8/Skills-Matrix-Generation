package com.smg.identity;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Effective-dated developer roles (PR-F033): readers see today's roles, source managers (the team administrators)
 * assign one from a date (audited). An assignment ends the open period on its start day; history is never rewritten.
 */
@RestController
@RequestMapping("/api/v1/developer-roles")
class DeveloperRoleController {
  record Role(long developerId, String roleCode, LocalDate validFrom, LocalDate validTo) {}

  record Assign(@NotNull @Positive Long developerId, @NotBlank @Size(max = 64) String roleCode,
      @NotNull LocalDate validFrom) {}

  private final JdbcClient jdbc;
  private final AuditService audit;
  private final IdentityService identities;
  private final Clock clock;

  DeveloperRoleController(JdbcClient jdbc, AuditService audit, IdentityService identities, Clock clock) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.identities = identities;
    this.clock = clock;
  }

  /** Roles valid today, optionally of one developer. */
  @GetMapping
  @PreAuthorize("hasAnyAuthority('MANAGE_SOURCES', 'VIEW_ASSESSMENTS')")
  List<Role> current(@RequestParam(name = "developerId", required = false) @Positive Long developerId) {
    return jdbc.sql("SELECT developer_id, role_code, valid_from, valid_to FROM developer_role WHERE valid_from <= :d "
        + "AND (valid_to IS NULL OR valid_to > :d) AND (:dev = 0 OR developer_id = :dev) ORDER BY developer_id")
        .param("d", LocalDate.now(clock)).param("dev", developerId == null ? 0L : developerId).query(Role.class).list();
  }

  @PostMapping
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  @Transactional
  ResponseEntity<Void> assign(@Valid @RequestBody Assign body, Authentication auth) {
    long dev = identities.canonical(body.developerId());
    jdbc.sql("SELECT id FROM developer WHERE id = ? FOR UPDATE").param(dev).query(Long.class).single();
    String role = body.roleCode().strip();
    if (jdbc.sql("SELECT COUNT(*) FROM role_target r JOIN taxonomy_version v ON v.id = r.taxonomy_version_id "
        + "WHERE v.status = 'ACTIVE' AND r.role_code = ?").param(role).query(Long.class).single() == 0) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown role code in the active taxonomy");
    }
    // A closed period is history: only the open one is ever ended, and nothing may overlap a closed one.
    if (jdbc.sql("SELECT COUNT(*) FROM developer_role WHERE developer_id = ? AND (valid_from >= ? OR valid_to > ?)")
        .params(dev, body.validFrom(), body.validFrom()).query(Long.class).single() > 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "A role period starts on or after this date or ends after it");
    }
    jdbc.sql("UPDATE developer_role SET valid_to = ? WHERE developer_id = ? AND valid_to IS NULL")
        .params(body.validFrom(), dev).update();
    jdbc.sql("INSERT INTO developer_role (developer_id, role_code, valid_from) VALUES (?, ?, ?)")
        .params(dev, role, body.validFrom()).update();
    audit.record(CONFIG, "DEVELOPER_ROLE_ASSIGNED", SUCCESS, auth.getName(), "DEVELOPER", String.valueOf(dev),
        role + " from " + body.validFrom());
    return ResponseEntity.status(HttpStatus.CREATED).build();
  }
}
