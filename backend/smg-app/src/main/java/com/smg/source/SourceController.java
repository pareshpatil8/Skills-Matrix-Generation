package com.smg.source;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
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
import org.springframework.web.bind.annotation.RestController;

/** Source endpoint API (UI-11): reads need VIEW_ASSESSMENTS or MANAGE_SOURCES, every change needs MANAGE_SOURCES. */
@RestController
@RequestMapping("/api/v1/sources")
class SourceController {
  // URL max 190 so that "old -> new" always fits the 400-character audit reason. The secret is write-only: it is
  // re-encrypted into the alias and is required whenever an alias gets bound to a URL (threat row 22).
  record Create(@NotNull SourceService.Kind kind, @NotBlank @Size(max = 100) String name,
      @NotBlank @Size(max = 190) String baseUrl, Long credentialAliasId, @Size(max = 2048) String secret,
      @NotNull Boolean enabled) {
    @Override
    public String toString() { // request bodies are DEBUG-logged by Spring MVC
      return "Create[kind=" + kind + ", name=" + name + ", baseUrl=" + baseUrl + ", credentialAliasId=" + credentialAliasId
          + ", secret=[PROTECTED], enabled=" + enabled + "]";
    }
  }

  record Update(@NotBlank @Size(max = 100) String name, @NotBlank @Size(max = 190) String baseUrl,
      Long credentialAliasId, @Size(max = 2048) String secret, @NotNull Boolean enabled) {
    @Override
    public String toString() {
      return "Update[name=" + name + ", baseUrl=" + baseUrl + ", credentialAliasId=" + credentialAliasId
          + ", secret=[PROTECTED], enabled=" + enabled + "]";
    }
  }

  /** Empty include = every visible project; a path covers its subgroups and projects; exclusion wins. */
  record Scope(@NotNull @Size(max = 100) List<@NotNull @Size(max = 200) String> include,
      @NotNull @Size(max = 100) List<@NotNull @Size(max = 200) String> exclude) {}

  private final SourceService sources;

  SourceController(SourceService sources) {
    this.sources = sources;
  }

  @GetMapping
  @PreAuthorize("hasAnyAuthority('MANAGE_SOURCES', 'VIEW_ASSESSMENTS')")
  List<SourceService.View> list() {
    return sources.list();
  }

  @GetMapping("/{id}")
  @PreAuthorize("hasAnyAuthority('MANAGE_SOURCES', 'VIEW_ASSESSMENTS')")
  SourceService.View get(@PathVariable("id") long id) {
    return sources.get(id);
  }

  @PostMapping
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  ResponseEntity<Void> create(@Valid @RequestBody Create body, Authentication auth) {
    long id = sources.create(body.kind(), body.name(), body.baseUrl(), body.credentialAliasId(), body.secret(),
        body.enabled(), auth.getName());
    return ResponseEntity.created(URI.create("/api/v1/sources/" + id)).build();
  }

  @PutMapping("/{id}")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  ResponseEntity<Void> update(@PathVariable("id") long id, @Valid @RequestBody Update body, Authentication auth) {
    sources.update(id, body.name(), body.baseUrl(), body.credentialAliasId(), body.secret(), body.enabled(),
        auth.getName());
    return ResponseEntity.noContent().build();
  }

  @PutMapping("/{id}/scope")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  ResponseEntity<Void> updateScope(@PathVariable("id") long id, @Valid @RequestBody Scope body, Authentication auth) {
    sources.updateScope(id, body.include(), body.exclude(), auth.getName());
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/{id}")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  ResponseEntity<Void> delete(@PathVariable("id") long id, Authentication auth) {
    sources.delete(id, auth.getName());
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/{id}/test")
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  SourceConnectionTester.Result test(@PathVariable("id") long id, Authentication auth) {
    return sources.test(id, auth.getName());
  }
}
