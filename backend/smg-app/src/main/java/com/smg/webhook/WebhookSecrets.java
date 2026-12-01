package com.smg.webhook;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import com.smg.source.SecretCipher;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Per-endpoint webhook secret: sealed like credential aliases, write-only, every change audited without the value. */
@Service
class WebhookSecrets {
  private record Sealed(byte[] ciphertext, String keyId) {}

  private final JdbcClient jdbc;
  private final SecretCipher cipher;
  private final AuditService audit;

  WebhookSecrets(JdbcClient jdbc, SecretCipher cipher, AuditService audit) {
    this.jdbc = jdbc;
    this.cipher = cipher;
    this.audit = audit;
  }

  private static String aad(long endpointId) {
    return "source_endpoint_webhook:" + endpointId;
  }

  /** Sets or rotates the secret of a GitLab endpoint; 404 for anything else. */
  void set(long endpointId, String secret, String actor) {
    int rows = jdbc.sql("UPDATE source_endpoint SET webhook_secret_ciphertext = ?, webhook_key_id = ?, "
            + "updated_at = CURRENT_TIMESTAMP, row_version = row_version + 1 WHERE id = ? AND kind = 'GITLAB'")
        .params(cipher.seal(secret, aad(endpointId)), cipher.keyId(), endpointId).update();
    if (rows == 0) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown GitLab source endpoint");
    }
    audit.record(CONFIG, "WEBHOOK_SECRET_SET", SUCCESS, actor, "SOURCE", String.valueOf(endpointId),
        "secret replaced; keyId " + cipher.keyId());
  }

  boolean configured(long endpointId) {
    record Counts(long n, long s) {}
    Counts c = jdbc.sql("SELECT COUNT(*) AS n, COUNT(webhook_key_id) AS s FROM source_endpoint "
        + "WHERE id = ? AND kind = 'GITLAB'").param(endpointId).query(Counts.class).single();
    if (c.n() == 0) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown GitLab source endpoint");
    }
    return c.s() == 1;
  }

  /** Secret of an enabled GitLab endpoint with one configured; callers must never return or log it. */
  Optional<String> secretOf(long endpointId) {
    return jdbc.sql("SELECT webhook_secret_ciphertext AS ciphertext, webhook_key_id AS key_id FROM source_endpoint "
            + "WHERE id = ? AND kind = 'GITLAB' AND enabled = 1 AND webhook_secret_ciphertext IS NOT NULL")
        .param(endpointId).query(Sealed.class).optional()
        .map(s -> cipher.open(s.ciphertext(), s.keyId(), aad(endpointId)));
  }
}
