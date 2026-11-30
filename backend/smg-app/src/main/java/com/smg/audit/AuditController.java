package com.smg.audit;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.Objects;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/audit")
class AuditController {
  private final AuditService audit;

  AuditController(AuditService audit) {
    this.audit = audit;
  }

  @GetMapping
  @PreAuthorize("hasAuthority('VIEW_AUDIT')")
  AuditService.Page list(
      @RequestParam(name = "category", required = false) AuditService.Category category,
      @RequestParam(name = "action", required = false) @Size(max = 64) String action,
      @RequestParam(name = "outcome", required = false) AuditService.Outcome outcome,
      @RequestParam(name = "actor", required = false) @Size(max = 100) String actor,
      @RequestParam(name = "from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
      @RequestParam(name = "to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
      @RequestParam(name = "page", defaultValue = "0") @Min(0) @Max(1_000_000) int page,
      @RequestParam(name = "size", defaultValue = "50") @Min(1) @Max(200) int size) {
    return audit.query(new AuditService.Filter(Objects.toString(category, null), action,
        Objects.toString(outcome, null), actor, from, to), page, size);
  }
}
