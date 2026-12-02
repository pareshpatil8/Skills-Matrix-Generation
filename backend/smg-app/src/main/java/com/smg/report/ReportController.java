package com.smg.report;

import jakarta.validation.Valid;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Governed exports (DRD 216). POST checks its permissions itself so that a denial lands in export_audit; the reads
 * need EXPORT_REPORTS and only ever show the caller's own exports; the file needs VIEW_ASSESSMENTS too.
 */
@RestController
@RequestMapping("/api/v1/reports/exports")
class ReportController {
  record Created(long jobId) {
  }

  private final ExportService exports;

  ReportController(ExportService exports) {
    this.exports = exports;
  }

  @PostMapping
  @PreAuthorize("isAuthenticated()") // EXPORT_REPORTS and VIEW_ASSESSMENTS are checked by ExportService (audited)
  @ResponseStatus(HttpStatus.ACCEPTED)
  Created request(@Valid @RequestBody ExportService.Request body, Authentication auth) {
    return new Created(exports.request(body, auth.getName(),
        auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).collect(Collectors.toSet())));
  }

  @GetMapping
  @PreAuthorize("hasAuthority('EXPORT_REPORTS')")
  List<ExportService.Job> list(Authentication auth) {
    return exports.list(auth.getName());
  }

  @GetMapping("/{id}")
  @PreAuthorize("hasAuthority('EXPORT_REPORTS')")
  ExportService.Job job(@PathVariable("id") long id, Authentication auth) {
    return exports.job(id, auth.getName());
  }

  /** The file holds results, so it needs VIEW_ASSESSMENTS as well, checked again at download time. */
  @GetMapping("/{id}/file")
  @PreAuthorize("hasAuthority('EXPORT_REPORTS') and hasAuthority('VIEW_ASSESSMENTS')")
  ResponseEntity<byte[]> file(@PathVariable("id") long id, Authentication auth) {
    ExportService.Download d = exports.download(id, auth.getName());
    return ResponseEntity.ok().contentType(MediaType.parseMediaType(d.format().mediaType))
        .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
            .filename("smg-export-" + id + "." + d.format().name().toLowerCase()).build().toString())
        .body(d.content());
  }
}
