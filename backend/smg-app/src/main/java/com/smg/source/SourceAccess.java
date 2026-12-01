package com.smg.source;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Narrow gateway for ingest modules: resolves an enabled SonarQube endpoint to its re-checked URL and decrypted secret. */
@Component
public class SourceAccess {
  /** The secret is for outbound calls only; callers must never return or log it. */
  public record Access(long endpointId, String baseUrl, String secret) {}

  private record Row(String kind, String baseUrl, Long credentialAliasId, boolean enabled) {}

  private final JdbcClient jdbc;
  private final CredentialService credentials;
  private final SourceUrlPolicy policy;

  SourceAccess(JdbcClient jdbc, CredentialService credentials, SourceUrlPolicy policy) {
    this.jdbc = jdbc;
    this.credentials = credentials;
    this.policy = policy;
  }

  /** 404 unknown endpoint, 409 not a SonarQube endpoint. */
  public void requireSonar(long endpointId) {
    row(endpointId);
  }

  /** As {@link #requireSonar}, and 409 when the endpoint is disabled or has no credential. */
  public Access sonar(long endpointId) {
    Row r = row(endpointId);
    if (!r.enabled() || r.credentialAliasId() == null) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Source is disabled or has no credential");
    }
    return new Access(endpointId, policy.check(r.baseUrl()), credentials.secret(r.credentialAliasId()));
  }

  private Row row(long endpointId) {
    Row r = jdbc.sql("SELECT kind, base_url, credential_alias_id, enabled FROM source_endpoint WHERE id = ?")
        .param(endpointId).query(Row.class).optional()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown source"));
    if (!r.kind().equals("SONARQUBE")) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Source is not a SonarQube endpoint");
    }
    return r;
  }
}
