package com.smg.ingest.sonar;

import com.smg.ingest.sonar.SonarModel.Coverage;
import com.smg.ingest.sonar.SonarModel.Snapshot;
import com.smg.source.SourceAccess;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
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
import org.springframework.web.bind.annotation.RestController;

/** SonarQube ingest API: reads need VIEW_ASSESSMENTS or MANAGE_SOURCES, every change or outbound call needs MANAGE_SOURCES. */
@RestController
@RequestMapping("/api/v1/sources/{endpointId}/sonar")
class SonarController {
  record LinkRequest(@NotBlank @Size(max = 255) String gitlabProjectRef, @NotBlank @Size(max = 400) String sonarProjectKey) {}

  private final SonarCollector collector;
  private final SonarLinks links;
  private final SonarStore store;
  private final SourceAccess access;

  SonarController(SonarCollector collector, SonarLinks links, SonarStore store, SourceAccess access) {
    this.collector = collector;
    this.links = links;
    this.store = store;
    this.access = access;
  }

  @PostMapping("/negotiate")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  Snapshot negotiate(@PathVariable("endpointId") long endpointId, Authentication auth) {
    return collector.negotiate(endpointId, auth.getName());
  }

  @GetMapping("/capabilities")
  @PreAuthorize("hasAnyAuthority('MANAGE_SOURCES', 'VIEW_ASSESSMENTS')")
  List<SonarModel.Capability> capabilities(@PathVariable("endpointId") long endpointId) {
    access.requireSonar(endpointId);
    return store.capabilities(endpointId);
  }

  @PostMapping("/links")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  ResponseEntity<Void> link(@PathVariable("endpointId") long endpointId, @Valid @RequestBody LinkRequest body, Authentication auth) {
    long id = links.create(endpointId, body.gitlabProjectRef(), body.sonarProjectKey(), auth.getName());
    return ResponseEntity.created(URI.create("/api/v1/sources/" + endpointId + "/sonar/links/" + id)).build();
  }

  @GetMapping("/links")
  @PreAuthorize("hasAnyAuthority('MANAGE_SOURCES', 'VIEW_ASSESSMENTS')")
  List<SonarLinks.Link> links(@PathVariable("endpointId") long endpointId) {
    return links.list(endpointId);
  }

  @PostMapping("/projects/{projectKey}/collect")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  List<Coverage> collect(@PathVariable("endpointId") long endpointId, @PathVariable("projectKey") String projectKey, Authentication auth) {
    return collector.collect(endpointId, SonarLinks.projectKey(projectKey), auth.getName());
  }

  @GetMapping("/projects/{projectKey}/coverage")
  @PreAuthorize("hasAnyAuthority('MANAGE_SOURCES', 'VIEW_ASSESSMENTS')")
  List<Coverage> coverage(@PathVariable("endpointId") long endpointId, @PathVariable("projectKey") String projectKey) {
    access.requireSonar(endpointId);
    return store.coverage(endpointId, SonarLinks.projectKey(projectKey));
  }
}
