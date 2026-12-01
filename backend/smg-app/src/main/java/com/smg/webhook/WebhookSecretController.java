package com.smg.webhook;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Webhook secret provisioning (MANAGE_SOURCES). The secret is write-only: reads only say whether one is configured. */
@RestController
@RequestMapping("/api/v1/sources/{id}/webhook-secret")
class WebhookSecretController {
  record Secret(@NotBlank @Size(min = 16, max = 255) String secret) {
    @Override
    public String toString() { // request bodies are DEBUG-logged by Spring MVC
      return "Secret[PROTECTED]";
    }
  }

  record State(boolean configured) {}

  private final WebhookSecrets secrets;

  WebhookSecretController(WebhookSecrets secrets) {
    this.secrets = secrets;
  }

  @PutMapping
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  ResponseEntity<Void> set(@PathVariable("id") long id, @Valid @RequestBody Secret body, Authentication auth) {
    secrets.set(id, body.secret(), auth.getName());
    return ResponseEntity.noContent().build();
  }

  @GetMapping
  @PreAuthorize("hasAuthority('MANAGE_SOURCES')")
  State get(@PathVariable("id") long id) {
    return new State(secrets.configured(id));
  }
}
