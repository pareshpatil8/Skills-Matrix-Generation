package com.smg.webhook;

import static com.smg.webhook.WebhookFixtures.SECRET;
import static com.smg.webhook.WebhookFixtures.delivery;
import static com.smg.webhook.WebhookFixtures.endpoint;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/** Production defaults for the scheme (https only) with a tiny per-endpoint rate limit. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class, properties = {"smg.sources.allow-plaintext-http=false",
    "smg.webhook.rate-limit-per-minute=3"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WebhookStrictApiTest {
  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired WebhookSecrets secrets;

  @Test
  void plainHttpIsRefusedBeforeAnythingElse() throws Exception {
    long ep = endpoint(jdbc, true);
    secrets.set(ep, SECRET, "admin");
    mvc.perform(delivery(ep, "push", SECRET)).andExpect(status().isForbidden());
    assertThat(jdbc.sql("SELECT COUNT(*) FROM source_event WHERE endpoint_id = ?").param(ep).query(Long.class).single()).isZero();
    mvc.perform(delivery(ep, "push", SECRET).secure(true)).andExpect(status().isAccepted());
  }

  @Test
  void overTheRateLimitIs429ForThatEndpointOnlyAndAuditedOnce() throws Exception {
    long ep = endpoint(jdbc, true);
    long other = endpoint(jdbc, true);
    secrets.set(ep, SECRET, "admin");
    for (int i = 0; i < 3; i++) {
      mvc.perform(delivery(ep, "push", SECRET).secure(true)).andExpect(status().isAccepted());
    }
    mvc.perform(delivery(ep, "push", SECRET).secure(true)).andExpect(status().isTooManyRequests());
    mvc.perform(delivery(ep, "push", "bad").secure(true)).andExpect(status().isTooManyRequests()); // flood of bad tokens too
    mvc.perform(delivery(other, "push", "bad").secure(true)).andExpect(status().isUnauthorized());
    assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'WEBHOOK_RATE_LIMITED' AND target_id = ?")
        .param(String.valueOf(ep)).query(Long.class).single()).isEqualTo(1);
  }
}
