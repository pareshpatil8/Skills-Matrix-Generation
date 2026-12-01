package com.smg.webhook;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.json.JsonMapper;

/** The 7 contract fixtures and helpers to build deliveries and endpoints. */
final class WebhookFixtures {
  static final Path DIR = Path.of("../../contracts/gitlab/webhooks");
  static final List<String> FAMILIES = List.of("push", "tag-push", "merge-request", "note-merge-request", "pipeline", "job",
      "system-hook-push");
  static final String SECRET = "whsec-0123456789-abcdef";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private WebhookFixtures() {}

  static String payload(String family) throws IOException {
    return Files.readString(DIR.resolve(family + ".payload.json"));
  }

  @SuppressWarnings("unchecked")
  static Map<String, String> headers(String family) throws IOException {
    return new LinkedHashMap<>(JSON.readValue(Files.readString(DIR.resolve(family + ".headers.json")), Map.class));
  }

  /** A delivery of the fixture with the given token and a fresh idempotency key (all fixtures share one). */
  static MockHttpServletRequestBuilder delivery(long endpoint, String family, String token) throws IOException {
    Map<String, String> h = headers(family);
    h.put("Idempotency-Key", UUID.randomUUID().toString());
    return post(endpoint, h, token, payload(family));
  }

  static MockHttpServletRequestBuilder post(long endpoint, Map<String, String> headers, String token, String body) {
    MockHttpServletRequestBuilder b = MockMvcRequestBuilders.post("/api/v1/webhooks/gitlab/" + endpoint).content(body);
    headers.forEach((k, v) -> {
      if (!k.equals("X-Gitlab-Token")) { // the fixture holds a placeholder
        b.header(k, v);
      }
    });
    return token == null ? b : b.header("X-Gitlab-Token", token);
  }

  static long endpoint(JdbcClient jdbc, boolean enabled) {
    String name = "wh-" + UUID.randomUUID();
    jdbc.sql("INSERT INTO source_endpoint (kind, name, base_url, enabled) VALUES ('GITLAB', ?, ?, ?)")
        .params(name, "https://" + name + ".example", enabled ? 1 : 0).update();
    return jdbc.sql("SELECT id FROM source_endpoint WHERE name = ?").param(name).query(Long.class).single();
  }
}
