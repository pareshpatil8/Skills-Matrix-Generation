package com.smg.identity;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Developer identities: lookup and coverage for readers; verify, reject and merge for source managers (audited). */
@RestController
@RequestMapping("/api/v1/identity")
class IdentityController {
  enum Verification { VERIFIED, UNVERIFIED, REJECTED }

  record Verify(Long developerId) {}

  record Merge(@NotNull Long intoDeveloperId) {}

  private final IdentityService identities;

  IdentityController(IdentityService identities) {
    this.identities = identities;
  }

  @GetMapping("/developers")
  @PreAuthorize("hasAnyAuthority('MANAGE_SOURCES', 'VIEW_ASSESSMENTS')")
  List<IdentityService.Developer> developers(@RequestParam(name = "q", defaultValue = "") @Size(max = 100) String q) {
    return identities.developers(q);
  }

  @GetMapping("/developers/{id}/coverage")
  @PreAuthorize("hasAnyAuthority('MANAGE_SOURCES', 'VIEW_ASSESSMENTS')")
  IdentityService.Coverage coverage(@PathVariable("id") long id) {
    return identities.coverage(id);
  }

  @GetMapping("/coverage")
  @PreAuthorize("hasAnyAuthority('MANAGE_SOURCES', 'VIEW_ASSESSMENTS')")
  IdentityService.Summary summary() {
    return identities.summary();
  }

  @GetMapping("/aliases")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  List<IdentityService.Alias> aliases(
      @RequestParam(name = "verification", defaultValue = "UNVERIFIED") Verification verification) {
    return identities.aliases(verification.name());
  }

  @PostMapping("/aliases/{id}/verify")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  ResponseEntity<Void> verify(@PathVariable("id") long id, @Valid @RequestBody Verify body, Authentication auth) {
    identities.verify(id, body.developerId(), auth.getName());
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/aliases/{id}/reject")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  ResponseEntity<Void> reject(@PathVariable("id") long id, Authentication auth) {
    identities.reject(id, auth.getName());
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/developers/{id}/merge")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  ResponseEntity<Void> merge(@PathVariable("id") long id, @Valid @RequestBody Merge body, Authentication auth) {
    identities.merge(id, body.intoDeveloperId(), auth.getName());
    return ResponseEntity.noContent().build();
  }
}
