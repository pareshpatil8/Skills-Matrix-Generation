package com.smg.ingest.sonar;

import com.smg.ingest.sonar.SonarModel.Capability;
import com.smg.ingest.sonar.SonarModel.Coverage;
import com.smg.ingest.sonar.SonarModel.Evidence;
import com.smg.ingest.sonar.SonarModel.Item;
import com.smg.ingest.sonar.SonarModel.Snapshot;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Persistence for T08. A collection run's versions, coverage and cursor commit together (data-model rule 3). */
@Service
class SonarStore {
  /** Coverage note prefix of evidence lost because the project was deleted or access revoked. */
  static final String SOURCE_GONE = "source deleted or access revoked: ";

  private final JdbcClient jdbc;
  private final Clock clock;

  SonarStore(JdbcClient jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /** True once any evidence of this project was collected (available or partial), or its link is already MISSING. */
  boolean collectedBefore(long endpointId, String projectKey) {
    return jdbc.sql("SELECT (SELECT COUNT(*) FROM sonar_coverage WHERE endpoint_id = ? AND project_key = ? "
        + "AND status IN ('AVAILABLE', 'PARTIAL')) + (SELECT COUNT(*) FROM sonar_project_link WHERE endpoint_id = ? "
        + "AND sonar_project_key = ? AND status = 'MISSING') FROM DUAL")
        .params(endpointId, projectKey, endpointId, projectKey).query(Long.class).single() > 0;
  }

  /** The linked project is gone or no longer readable: its evidence shows {@code sourceAvailable=false}. */
  void markMissing(long linkId) {
    jdbc.sql("UPDATE sonar_project_link SET status = 'MISSING' WHERE id = ?").param(linkId).update();
  }

  @Transactional
  void saveSnapshot(long endpointId, Snapshot s) {
    jdbc.sql("DELETE FROM sonar_capability WHERE endpoint_id = ?").param(endpointId).update();
    for (Capability c : s.capabilities()) {
      jdbc.sql("INSERT INTO sonar_capability (endpoint_id, capability, status, reason, server_version, edition) "
          + "VALUES (?, ?, ?, ?, ?, ?)").params(endpointId, c.capability(), c.status(), c.reason(), s.version(), s.edition())
          .update();
    }
  }

  List<Capability> capabilities(long endpointId) {
    return jdbc.sql("SELECT capability, status, reason FROM sonar_capability WHERE endpoint_id = ? ORDER BY capability")
        .param(endpointId).query(Capability.class).list();
  }

  /** The link that owns this project's evidence; collecting an unlinked project is refused before any network call. */
  long linkId(long endpointId, String projectKey) {
    return jdbc.sql("SELECT id FROM sonar_project_link WHERE endpoint_id = ? AND sonar_project_key = ?")
        .params(endpointId, projectKey).query(Long.class).optional()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Sonar project is not linked to a GitLab project"));
  }

  Optional<String> cursor(long endpointId, String projectKey) {
    return jdbc.sql("SELECT last_successful_value FROM sonar_cursor WHERE endpoint_id = ? AND project_key = ?")
        .params(endpointId, projectKey).query(String.class).optional();
  }

  List<Coverage> coverage(long endpointId, String projectKey) {
    return jdbc.sql("SELECT evidence, status, note, object_count, collected_at FROM sonar_coverage "
        + "WHERE endpoint_id = ? AND project_key = ? ORDER BY evidence").params(endpointId, projectKey)
        .query(Coverage.class).list();
  }

  @Transactional
  void persist(long endpointId, String projectKey, List<Evidence> results) {
    long linkId = linkId(endpointId, projectKey);
    long cursorId = cursorId(endpointId, projectKey);
    OffsetDateTime started = OffsetDateTime.now(clock);
    int count = results.stream().mapToInt(e -> e.items().size()).sum();
    jdbc.sql("INSERT INTO collection_batch (sonar_cursor_id, object_count, started_at, finished_at) VALUES (?, ?, ?, ?)")
        .params(cursorId, count, started, started).update();
    long batchId = jdbc.sql("SELECT MAX(id) FROM collection_batch WHERE sonar_cursor_id = ?").param(cursorId)
        .query(Long.class).single();
    for (Evidence e : results) {
      e.items().forEach(i -> saveVersion(endpointId, linkId, batchId, i, started));
      saveCoverage(endpointId, projectKey, e);
      if (e.cursor() != null) {
        jdbc.sql("UPDATE sonar_cursor SET last_successful_value = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?")
            .params(e.cursor(), cursorId).update();
      }
    }
    boolean gone = results.stream().anyMatch(e -> e.note() != null && e.note().startsWith(SOURCE_GONE));
    jdbc.sql("UPDATE sonar_project_link SET status = ? WHERE id = ?").params(gone ? "MISSING" : "ACTIVE", linkId).update();
  }

  private long cursorId(long endpointId, String projectKey) {
    String find = "SELECT id FROM sonar_cursor WHERE endpoint_id = ? AND project_key = ?";
    return jdbc.sql(find).params(endpointId, projectKey).query(Long.class).optional().orElseGet(() -> {
      jdbc.sql("INSERT INTO sonar_cursor (endpoint_id, project_key) VALUES (?, ?)").params(endpointId, projectKey).update();
      return jdbc.sql(find).params(endpointId, projectKey).query(Long.class).single();
    });
  }

  /** Adds a revision only when the content fingerprint differs from the newest one (PR-F011). */
  private void saveVersion(long endpointId, long linkId, long batchId, Item i, OffsetDateTime collectedAt) {
    long objectId = jdbc.sql("SELECT id FROM source_object WHERE endpoint_id = ? AND object_type = ? AND external_id = ?")
        .params(endpointId, i.type(), i.externalId()).query(Long.class).optional().orElseGet(() -> {
          jdbc.sql("INSERT INTO source_object (endpoint_id, sonar_project_link_id, object_type, external_id) "
              + "VALUES (?, ?, ?, ?)").params(endpointId, linkId, i.type(), i.externalId()).update();
          return jdbc.sql("SELECT id FROM source_object WHERE endpoint_id = ? AND object_type = ? AND external_id = ?")
              .params(endpointId, i.type(), i.externalId()).query(Long.class).single();
        });
    String fingerprint = sha256(i.payload());
    record Latest(int revision, String fingerprint) {}
    Optional<Latest> latest = jdbc.sql("SELECT revision, content_fingerprint AS fingerprint FROM source_object_version "
        + "WHERE source_object_id = ? ORDER BY revision DESC FETCH FIRST 1 ROWS ONLY").param(objectId)
        .query(Latest.class).optional();
    if (latest.isPresent() && latest.get().fingerprint().equals(fingerprint)) {
      return;
    }
    OffsetDateTime time = i.eventTime() == null ? collectedAt : i.eventTime(); // a branch never analysed has no source time
    jdbc.sql("INSERT INTO source_object_version (source_object_id, revision, content_fingerprint, event_time, updated_time, "
        + "batch_id, payload_json) VALUES (?, ?, ?, ?, ?, ?, ?)").params(objectId,
        latest.map(Latest::revision).orElse(0) + 1, fingerprint, time, time, batchId, i.payload()).update();
  }

  private void saveCoverage(long endpointId, String projectKey, Evidence e) {
    int rows = jdbc.sql("UPDATE sonar_coverage SET status = ?, note = ?, object_count = ?, collected_at = CURRENT_TIMESTAMP "
        + "WHERE endpoint_id = ? AND project_key = ? AND evidence = ?")
        .params(e.status(), e.note(), e.items().size(), endpointId, projectKey, e.name()).update();
    if (rows == 0) {
      jdbc.sql("INSERT INTO sonar_coverage (endpoint_id, project_key, evidence, status, note, object_count) "
          + "VALUES (?, ?, ?, ?, ?, ?)").params(endpointId, projectKey, e.name(), e.status(), e.note(), e.items().size())
          .update();
    }
  }

  static String sha256(String s) {
    return digest("SHA-256", s);
  }

  static String digest(String algorithm, String s) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(s.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) { // every JRE ships SHA-256; the parameter exists so a test can reach this branch
      throw new IllegalStateException(e);
    }
  }
}
