package com.smg.ingest.sonar;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import com.smg.source.SourceAccess;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Manual GitLab project to Sonar project key mapping (PR-F010). Ambiguous mappings are rejected, never guessed. */
@Service
class SonarLinks {
  record Link(long id, long endpointId, String gitlabProjectRef, String sonarProjectKey, OffsetDateTime effectiveFrom) {}

  /** SonarQube project keys allow letters, digits and - _ . : (max 400). */
  static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.:-]{1,400}");
  private static final Pattern REF = Pattern.compile("[A-Za-z0-9_./-]{1,255}");

  private final JdbcClient jdbc;
  private final AuditService audit;
  private final SourceAccess access;

  SonarLinks(JdbcClient jdbc, AuditService audit, SourceAccess access) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.access = access;
  }

  static String projectKey(String key) {
    if (!KEY.matcher(key).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Sonar project key");
    }
    return key;
  }

  @Transactional
  long create(long endpointId, String gitlabProjectRef, String sonarProjectKey, String actor) {
    access.requireSonar(endpointId);
    projectKey(sonarProjectKey);
    if (!REF.matcher(gitlabProjectRef).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid GitLab project reference");
    }
    // The path is resolved once to the project row (GitLab's numeric id), so a later rename keeps the link.
    List<Long> projects = jdbc.sql("SELECT id FROM gitlab_project WHERE path_with_namespace = ?").param(gitlabProjectRef)
        .query(Long.class).list();
    if (projects.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown GitLab project");
    }
    if (projects.size() > 1) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "GitLab project path is ambiguous across sources");
    }
    try {
      jdbc.sql("INSERT INTO sonar_project_link (endpoint_id, gitlab_project_ref, project_id, sonar_project_key, "
          + "created_by) VALUES (?, ?, ?, ?, (SELECT id FROM app_user WHERE username = ?))")
          .params(endpointId, gitlabProjectRef, projects.get(0), sonarProjectKey, actor).update();
    } catch (DuplicateKeyException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Either side of this link is already linked");
    }
    audit.record(CONFIG, "SONAR_LINK_CREATED", SUCCESS, actor, "SONAR_LINK", gitlabProjectRef, sonarProjectKey);
    return jdbc.sql("SELECT id FROM sonar_project_link WHERE endpoint_id = ? AND project_id = ?")
        .params(endpointId, projects.get(0)).query(Long.class).single();
  }

  List<Link> list(long endpointId) {
    access.requireSonar(endpointId);
    return jdbc.sql("SELECT id, endpoint_id, gitlab_project_ref, sonar_project_key, effective_from FROM sonar_project_link "
        + "WHERE endpoint_id = ? ORDER BY gitlab_project_ref").param(endpointId).query(Link.class).list();
  }
}
