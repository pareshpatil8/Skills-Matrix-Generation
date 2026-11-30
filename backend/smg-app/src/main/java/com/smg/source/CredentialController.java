package com.smg.source;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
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

/** Credential alias API (UI-11). The secret is accepted on create and rotate and never returned. */
@RestController
@RequestMapping("/api/v1/credentials")
@PreAuthorize("hasAuthority('MANAGE_SOURCES')")
class CredentialController {
  record Create(@NotBlank @Size(max = 100) @Pattern(regexp = "[A-Za-z0-9._-]*") String alias,
      @NotBlank @Size(max = 2048) String secret) {
    @Override
    public String toString() { // request bodies are DEBUG-logged by Spring MVC
      return "Create[alias=" + alias + ", secret=[PROTECTED]]";
    }
  }

  record Rotate(@NotBlank @Size(max = 2048) String secret) {
    @Override
    public String toString() {
      return "Rotate[secret=[PROTECTED]]";
    }
  }

  private final CredentialService credentials;

  CredentialController(CredentialService credentials) {
    this.credentials = credentials;
  }

  @GetMapping
  List<CredentialService.View> list() {
    return credentials.list();
  }

  @PostMapping
  ResponseEntity<Void> create(@Valid @RequestBody Create body, Authentication auth) {
    long id = credentials.create(body.alias(), body.secret(), auth.getName());
    return ResponseEntity.created(URI.create("/api/v1/credentials/" + id)).build();
  }

  @PutMapping("/{id}/secret")
  ResponseEntity<Void> rotate(@PathVariable("id") long id, @Valid @RequestBody Rotate body, Authentication auth) {
    credentials.rotate(id, body.secret(), auth.getName());
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/{id}")
  ResponseEntity<Void> delete(@PathVariable("id") long id, Authentication auth) {
    credentials.delete(id, auth.getName());
    return ResponseEntity.noContent().build();
  }
}
