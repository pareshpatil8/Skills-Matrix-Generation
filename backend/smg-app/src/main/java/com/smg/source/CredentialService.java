package com.smg.source;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Credential aliases (PR-F062): write-only secrets, every change audited without the value. */
@Service
public class CredentialService {
  /** Metadata only: the secret is never part of any response. */
  record View(long id, String alias, String keyId, OffsetDateTime createdAt, OffsetDateTime rotatedAt) {}

  private record Sealed(byte[] ciphertext, String keyId) {}

  /** Placeholder until the row id (the AAD) is known; replaced in the same transaction. */
  private static final byte[] PENDING = {0};

  private final JdbcClient jdbc;
  private final AuditService audit;
  private final SecretCipher cipher;

  CredentialService(JdbcClient jdbc, AuditService audit, SecretCipher cipher) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.cipher = cipher;
  }

  List<View> list() {
    return jdbc.sql("SELECT id, alias, key_id, created_at, rotated_at FROM credential_alias ORDER BY alias")
        .query(View.class).list();
  }

  @Transactional
  long create(String alias, String secret, String actor) {
    try {
      jdbc.sql("INSERT INTO credential_alias (alias, secret_ciphertext, key_id, created_by) "
              + "VALUES (?, ?, ?, (SELECT id FROM app_user WHERE username = ?))")
          .params(alias, PENDING, cipher.keyId(), actor).update();
    } catch (DuplicateKeyException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Credential alias already exists");
    }
    long id = jdbc.sql("SELECT id FROM credential_alias WHERE alias = ?").param(alias).query(Long.class).single();
    jdbc.sql("UPDATE credential_alias SET secret_ciphertext = ? WHERE id = ?").params(cipher.seal(secret, id), id).update();
    audit.record(CONFIG, "CREDENTIAL_CREATED", SUCCESS, actor, "CREDENTIAL", alias, null);
    return id;
  }

  /** Audited old to new for every changed field except the secret itself. */
  @Transactional
  void rotate(long id, String secret, String actor) {
    record Old(String alias, String keyId) {}
    Old old = jdbc.sql("SELECT alias, key_id FROM credential_alias WHERE id = ?").param(id).query(Old.class).optional()
        .orElseThrow(CredentialService::notFound);
    jdbc.sql("UPDATE credential_alias SET secret_ciphertext = ?, key_id = ?, rotated_at = CURRENT_TIMESTAMP, "
        + "row_version = row_version + 1 WHERE id = ?").params(cipher.seal(secret, id), cipher.keyId(), id).update();
    audit.record(CONFIG, "CREDENTIAL_ROTATED", SUCCESS, actor, "CREDENTIAL", old.alias(),
        "secret replaced; keyId " + old.keyId() + " -> " + cipher.keyId());
  }

  /** Refuses while a source endpoint still uses the alias. */
  @Transactional
  void delete(long id, String actor) {
    String alias = alias(id);
    int rows = jdbc.sql("DELETE FROM credential_alias WHERE id = ? "
        + "AND NOT EXISTS (SELECT 1 FROM source_endpoint WHERE credential_alias_id = ?)").params(id, id).update();
    if (rows == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Credential alias is in use by a source endpoint");
    }
    audit.record(CONFIG, "CREDENTIAL_DELETED", SUCCESS, actor, "CREDENTIAL", alias, null);
  }

  /** Decrypted secret for outbound calls only; callers must never return or log it. */
  public String secret(long id) {
    Sealed s = jdbc.sql("SELECT secret_ciphertext AS ciphertext, key_id FROM credential_alias WHERE id = ?").param(id)
        .query(Sealed.class).optional().orElseThrow(CredentialService::notFound);
    return cipher.open(s.ciphertext(), s.keyId(), id);
  }

  boolean exists(long id) {
    return jdbc.sql("SELECT COUNT(*) FROM credential_alias WHERE id = ?").param(id).query(Long.class).single() == 1;
  }

  private String alias(long id) {
    return jdbc.sql("SELECT alias FROM credential_alias WHERE id = ?").param(id).query(String.class).optional()
        .orElseThrow(CredentialService::notFound);
  }

  private static ResponseStatusException notFound() {
    return new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown credential alias");
  }
}
