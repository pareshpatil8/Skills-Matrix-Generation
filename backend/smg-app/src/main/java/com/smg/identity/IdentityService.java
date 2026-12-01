package com.smg.identity;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Credit, coverage and the manual identity decisions (verify, reject, merge). A contribution is credited to the
 * canonical developer of its GitLab user, or of the VERIFIED alias owning its actor key; nothing else is credited.
 */
@Service
public class IdentityService {
  public record Credit(long linkId, long objectVersionId, String role, String provenance, BigDecimal confidence) {}

  record Developer(long id, long endpointId, long gitlabUserId, String username, String displayName, String status,
      Long mergedIntoId) {}

  record Alias(long id, Long developerId, String aliasType, String aliasValue, String verification, String basis,
      String ambiguityReason, String reviewedBy, OffsetDateTime reviewedAt) {}

  /** PR-F046 per developer: pending = contributions waiting on an UNVERIFIED alias suggested for this developer. */
  record Coverage(long developerId, List<Developer> identities, List<Alias> aliases, List<String> sourcesSeen,
      List<String> coverageGaps, long creditedContributions, long pendingContributions) {}

  record Summary(long unattributableContributions, long unverifiedAliases) {}

  private static final String CANONICAL = "COALESCE(d.merged_into_id, d.id)";
  private static final String LINKS = " FROM contribution_link l LEFT JOIN developer_alias a ON a.verified_key = "
      + "l.actor_key JOIN developer d ON d.id = COALESCE(l.developer_id, a.developer_id)";
  private static final String OF_DEVELOPER = " WHERE " + CANONICAL + " = ?";
  private static final String CREDITED = LINKS + OF_DEVELOPER;
  private static final String UNCREDITED = " NOT EXISTS (SELECT 1 FROM developer_alias v WHERE v.verified_key = l.actor_key)";
  private static final String DEVELOPER = "SELECT id, endpoint_id, gitlab_user_id, username, display_name, status, "
      + "merged_into_id FROM developer";
  private static final String ALIAS = "SELECT id, developer_id, alias_type, alias_value, verification, basis, "
      + "ambiguity_reason, reviewed_by, reviewed_at FROM developer_alias";

  private final JdbcClient jdbc;
  private final AuditService audit;
  private final IdentityResolver resolver;

  IdentityService(JdbcClient jdbc, AuditService audit, IdentityResolver resolver) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.resolver = resolver;
  }

  /** Credited contributions of a developer, including merged duplicates (T19 input). */
  public List<Credit> credits(long developerId) {
    return jdbc.sql("SELECT l.id AS link_id, l.object_version_id, l.role, l.provenance, l.confidence" + CREDITED
        + " ORDER BY l.id").param(canonical(developerId)).query(Credit.class).list();
  }

  /** The canonical developer id (follows a merge); 404 when unknown. */
  public long canonical(long developerId) {
    return jdbc.sql("SELECT " + CANONICAL + " FROM developer d WHERE d.id = ?").param(developerId).query(Long.class)
        .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown developer"));
  }

  /** Up to 500 developers whose username or display name contains {@code query} (case-insensitive; blank = all). */
  List<Developer> developers(String query) {
    String q = query.strip().toLowerCase(Locale.ROOT);
    String where = q.isEmpty() ? "" : " WHERE INSTR(LOWER(username), :q) > 0 OR INSTR(LOWER(display_name), :q) > 0";
    return jdbc.sql(DEVELOPER + where + " ORDER BY id FETCH FIRST 500 ROWS ONLY").params(java.util.Map.of("q", q))
        .query(Developer.class).list();
  }

  List<Alias> aliases(String verification) {
    return jdbc.sql(ALIAS + " WHERE verification = ? ORDER BY id FETCH FIRST 500 ROWS ONLY").param(verification)
        .query(Alias.class).list();
  }

  Coverage coverage(long developerId) {
    long id = canonical(developerId);
    List<Developer> identities = jdbc.sql(DEVELOPER + " d WHERE " + CANONICAL + " = ? ORDER BY id").param(id)
        .query(Developer.class).list();
    List<Alias> aliases = jdbc.sql(ALIAS + " WHERE developer_id IN (SELECT d.id FROM developer d WHERE " + CANONICAL
        + " = ?) ORDER BY id").param(id).query(Alias.class).list();
    String projects = "SELECT DISTINCT o.project_id, o.sonar_project_link_id" + LINKS + " JOIN source_object_version sv "
        + "ON sv.id = l.object_version_id JOIN source_object o ON o.id = sv.source_object_id" + OF_DEVELOPER;
    List<String> seen = jdbc.sql("SELECT COALESCE(g.path_with_namespace, 'sonar:' || s.sonar_project_key) FROM ("
        + projects + ") p LEFT JOIN gitlab_project g ON g.id = p.project_id LEFT JOIN sonar_project_link s "
        + "ON s.id = p.sonar_project_link_id ORDER BY 1").param(id).query(String.class).list();
    List<String> gaps = jdbc.sql("SELECT g.path_with_namespace || ' ' || c.item || ' ' || c.status FROM (" + projects
        + ") p JOIN gitlab_project g ON g.id = p.project_id JOIN collection_coverage c ON c.project_id = g.id "
        + "WHERE c.status <> 'COLLECTED' ORDER BY 1").param(id).query(String.class).list();
    long credited = jdbc.sql("SELECT COUNT(*)" + CREDITED).param(id).query(Long.class).single();
    long pending = jdbc.sql("SELECT COUNT(*) FROM contribution_link l WHERE l.actor_key IN (SELECT a.alias_type || ':' "
        + "|| a.alias_value FROM developer_alias a JOIN developer d ON d.id = a.developer_id WHERE a.verification = "
        + "'UNVERIFIED' AND " + CANONICAL + " = ?) AND" + UNCREDITED).param(id).query(Long.class).single();
    return new Coverage(id, identities, aliases, seen, gaps, credited, pending);
  }

  Summary summary() {
    return new Summary(jdbc.sql("SELECT COUNT(*) FROM contribution_link l WHERE l.developer_id IS NULL AND" + UNCREDITED)
        .query(Long.class).single(), jdbc.sql("SELECT COUNT(*) FROM developer_alias WHERE verification = 'UNVERIFIED'")
        .query(Long.class).single());
  }

  /**
   * Verifies an alias for its candidate or for {@code developerId}. Refused while another row of the same value is
   * VERIFIED (reject it first), so a value never has two owners. Open sightings of the value are closed.
   */
  @Transactional
  void verify(long aliasId, Long developerId, String actor) {
    Alias a = lock(aliasId);
    Long candidate = developerId != null ? developerId : a.developerId();
    if (candidate == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "developerId is required: the alias has no candidate");
    }
    long owner = canonical(candidate);
    String key = a.aliasType() + ":" + a.aliasValue();
    if (jdbc.sql("SELECT COUNT(*) FROM developer_alias WHERE verified_key = ?").param(key).query(Long.class).single() > 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "The alias is already verified; reject it first");
    }
    String row = " WHERE alias_type = ? AND alias_value = ? AND developer_id = ?";
    if (jdbc.sql("SELECT COUNT(*) FROM developer_alias" + row).params(a.aliasType(), a.aliasValue(), owner)
        .query(Long.class).single() == 0) {
      resolver.insert(owner, a.aliasType(), a.aliasValue(), "MANUAL", null);
    }
    jdbc.sql("UPDATE developer_alias SET verification = 'VERIFIED', verified_key = ?, ambiguity_reason = NULL, "
        + "reviewed_by = ?, reviewed_at = CURRENT_TIMESTAMP" + row).params(key, actor, a.aliasType(), a.aliasValue(), owner)
        .update();
    jdbc.sql("DELETE FROM developer_alias WHERE alias_type = ? AND alias_value = ? AND developer_id IS NULL")
        .params(a.aliasType(), a.aliasValue()).update();
    audit.record(CONFIG, "IDENTITY_ALIAS_VERIFIED", SUCCESS, actor, "ALIAS", String.valueOf(aliasId),
        a.aliasType() + " -> developer " + owner);
  }

  /** Rejects a claim for good (removing any credit it gave), then re-derives automatic verification of the value. */
  @Transactional
  void reject(long aliasId, String actor) {
    Alias a = lock(aliasId);
    if ("REJECTED".equals(a.verification())) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "The alias is already rejected");
    }
    jdbc.sql("UPDATE developer_alias SET verification = 'REJECTED', verified_key = NULL, reviewed_by = ?, "
        + "reviewed_at = CURRENT_TIMESTAMP WHERE id = ?").params(actor, aliasId).update();
    resolver.reconcile(a.aliasType(), a.aliasValue());
    audit.record(CONFIG, "IDENTITY_ALIAS_REJECTED", SUCCESS, actor, "ALIAS", String.valueOf(aliasId), a.aliasType());
  }

  /** Merges a duplicate profile (e.g. the same person on two GitLab endpoints) into a canonical one. */
  @Transactional
  void merge(long sourceId, long intoId, String actor) {
    if (sourceId == intoId) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A developer cannot be merged into itself");
    }
    List<Developer> both = jdbc.sql(DEVELOPER + " WHERE id IN (?, ?) ORDER BY id FOR UPDATE").params(sourceId, intoId)
        .query(Developer.class).list();
    if (both.size() < 2) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown developer");
    }
    if (both.stream().anyMatch(d -> d.mergedIntoId() != null)) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "A merged developer cannot take part in another merge");
    }
    jdbc.sql("UPDATE developer SET merged_into_id = ? WHERE merged_into_id = ?").params(intoId, sourceId).update();
    jdbc.sql("UPDATE developer SET status = 'MERGED', merged_into_id = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?")
        .params(intoId, sourceId).update();
    audit.record(CONFIG, "DEVELOPER_MERGED", SUCCESS, actor, "DEVELOPER", String.valueOf(sourceId), "into " + intoId);
  }

  private Alias lock(long aliasId) {
    return jdbc.sql(ALIAS + " WHERE id = ? FOR UPDATE").param(aliasId).query(Alias.class).optional()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown alias"));
  }
}
