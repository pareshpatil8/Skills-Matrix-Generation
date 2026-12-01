package com.smg.webhook;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Unauthenticated by session, CSRF-exempt (SecurityConfig); the per-endpoint secret is the credential. */
@RestController
class WebhookController {
  private final WebhookReceiver receiver;

  WebhookController(WebhookReceiver receiver) {
    this.receiver = receiver;
  }

  @PostMapping("/api/v1/webhooks/gitlab/{endpointId}")
  ResponseEntity<Map<String, String>> receive(@PathVariable("endpointId") long endpointId, HttpServletRequest req)
      throws IOException {
    WebhookReceiver.Outcome o = receiver.receive(endpointId, req);
    return ResponseEntity.status(o.status).body(Map.of("status", o.name().toLowerCase(java.util.Locale.ROOT)));
  }
}
