package com.smg.taxonomy;

import com.smg.taxonomy.CandidateService.Candidate;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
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

/** Emerging-skill candidates (PR-F006): anyone who maintains the taxonomy proposes, only an approver decides. */
@RestController
@RequestMapping("/api/v1/taxonomy/candidates")
class CandidateController {
  record Proposal(@NotBlank @Pattern(regexp = Taxonomy.CODE) String technologyCode,
      @NotBlank @Pattern(regexp = Taxonomy.CODE) String code, @NotBlank @Size(max = 200) String name,
      @Size(max = 1000) String rationale, @NotNull @Min(0) Integer evidenceCount) {}

  record Approval(@NotNull Long draftVersionId) {}

  private final CandidateService candidates;

  CandidateController(CandidateService candidates) {
    this.candidates = candidates;
  }

  @PostMapping
  @PreAuthorize("hasAuthority('MANAGE_TAXONOMY')")
  ResponseEntity<Void> propose(@Valid @RequestBody Proposal body, Authentication auth) {
    long id = candidates.propose(body.technologyCode(), body.code(), body.name(), body.rationale(),
        body.evidenceCount(), auth.getName());
    return ResponseEntity.created(URI.create("/api/v1/taxonomy/candidates/" + id)).build();
  }

  @GetMapping
  @PreAuthorize("hasAnyAuthority('MANAGE_TAXONOMY', 'APPROVE_METHODOLOGY')")
  List<Candidate> list(@RequestParam(name = "status", required = false) CandidateService.Status status) {
    return candidates.list(status);
  }

  @PostMapping("/{id}/approve")
  @PreAuthorize("hasAuthority('APPROVE_METHODOLOGY')")
  ResponseEntity<Void> approve(@PathVariable("id") long id, @Valid @RequestBody Approval body, Authentication auth) {
    candidates.approve(id, body.draftVersionId(), auth.getName());
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/{id}/reject")
  @PreAuthorize("hasAuthority('APPROVE_METHODOLOGY')")
  ResponseEntity<Void> reject(@PathVariable("id") long id, Authentication auth) {
    candidates.reject(id, auth.getName());
    return ResponseEntity.noContent().build();
  }
}
