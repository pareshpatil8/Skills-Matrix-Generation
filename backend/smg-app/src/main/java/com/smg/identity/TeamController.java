package com.smg.identity;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Teams and dated memberships: readers list, source managers change (audited). */
@RestController
@RequestMapping("/api/v1/teams")
class TeamController {
  record TeamBody(@NotBlank @Size(max = 100) String name, @Size(max = 500) String description) {}

  record MemberBody(@NotNull Long developerId, @NotNull LocalDate validFrom, LocalDate validTo) {}

  record PeriodEnd(LocalDate validTo) {}

  private final TeamService teams;

  TeamController(TeamService teams) {
    this.teams = teams;
  }

  @PostMapping
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  ResponseEntity<Void> create(@Valid @RequestBody TeamBody body, Authentication auth) {
    long id = teams.create(body.name().strip(), body.description(), auth.getName());
    return ResponseEntity.created(URI.create("/api/v1/teams/" + id)).build();
  }

  @GetMapping
  @PreAuthorize("hasAnyAuthority('MANAGE_SOURCES', 'VIEW_ASSESSMENTS')")
  List<TeamService.Team> list() {
    return teams.list();
  }

  @PutMapping("/{id}")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  ResponseEntity<Void> update(@PathVariable("id") long id, @Valid @RequestBody TeamBody body, Authentication auth) {
    teams.update(id, body.name().strip(), body.description(), auth.getName());
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/{id}")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  ResponseEntity<Void> delete(@PathVariable("id") long id, Authentication auth) {
    teams.delete(id, auth.getName());
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/{id}/members")
  @PreAuthorize("hasAnyAuthority('MANAGE_SOURCES', 'VIEW_ASSESSMENTS')")
  List<TeamService.Member> members(@PathVariable("id") long id,
      @RequestParam(name = "asOf", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
    return teams.members(id, asOf);
  }

  @PostMapping("/{id}/members")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  ResponseEntity<Void> addMember(@PathVariable("id") long id, @Valid @RequestBody MemberBody body, Authentication auth) {
    long dev = teams.addMember(id, body.developerId(), body.validFrom(), body.validTo(), auth.getName());
    return ResponseEntity.created(URI.create("/api/v1/teams/" + id + "/members/" + dev + "/" + body.validFrom())).build();
  }

  @PutMapping("/{id}/members/{developerId}/{validFrom}")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  ResponseEntity<Void> endMember(@PathVariable("id") long id, @PathVariable("developerId") long developerId,
      @PathVariable("validFrom") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate validFrom,
      @RequestBody PeriodEnd body, Authentication auth) {
    teams.endMember(id, developerId, validFrom, body.validTo(), auth.getName());
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/{id}/members/{developerId}/{validFrom}")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  ResponseEntity<Void> removeMember(@PathVariable("id") long id, @PathVariable("developerId") long developerId,
      @PathVariable("validFrom") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate validFrom,
      Authentication auth) {
    teams.removeMember(id, developerId, validFrom, auth.getName());
    return ResponseEntity.noContent().build();
  }
}
