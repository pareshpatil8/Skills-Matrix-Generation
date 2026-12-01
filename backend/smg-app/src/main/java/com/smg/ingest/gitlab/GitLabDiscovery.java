package com.smg.ingest.gitlab;

import static com.smg.ingest.gitlab.GitLabClient.id;
import static com.smg.ingest.gitlab.GitLabClient.text;

import java.util.List;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Project discovery (DRD §6.1 step 1, PR-F003). The token's memberships are the universe; endpoint include/exclude
 * rules narrow it. Rows are keyed by GitLab's numeric id, so a rename or transfer only updates the path.
 */
@Component
public class GitLabDiscovery {
  private static final Logger log = LoggerFactory.getLogger(GitLabDiscovery.class);

  static final String PROJECTS = "/projects?membership=true&simple=true&pagination=keyset&order_by=id&sort=asc"
      + "&per_page=100";

  private final GitLabEndpoints endpoints;
  private final JdbcClient jdbc;
  private final TransactionTemplate tx;

  GitLabDiscovery(GitLabEndpoints endpoints, DataSource dataSource, PlatformTransactionManager txManager) {
    this.endpoints = endpoints;
    this.jdbc = JdbcClient.create(dataSource);
    this.tx = new TransactionTemplate(txManager);
  }

  /**
   * Discovers {@code endpointId}, or every GitLab endpoint when null (run open, refresh, the scheduler, unknown webhook
   * projects). An endpoint that cannot be read or opened keeps its stored project statuses; returns how many were
   * discovered.
   */
  public int refresh(Long endpointId) {
    List<Long> ids = endpointId != null ? List.of(endpointId)
        : jdbc.sql("SELECT id FROM source_endpoint WHERE kind = 'GITLAB' ORDER BY id").query(Long.class).list();
    int done = 0;
    for (long id : ids) {
      try {
        discover(id);
        done++;
      } catch (RuntimeException e) { // best effort (unreadable, unusable credential, ...): never blocks a run
        log.warn("GitLab discovery of endpoint {} failed: {}", id, e.toString());
      }
    }
    return done;
  }

  /** Returns the ids of the in-scope (ACTIVE) projects. No connection is held while GitLab is read. */
  List<Long> discover(long endpointId) {
    GitLabEndpoints.Endpoint endpoint = endpoints.open(endpointId);
    List<JsonNode> projects = endpoint.client().all(PROJECTS);
    return tx.execute(s -> {
      jdbc.sql("UPDATE gitlab_project SET status = 'MISSING', updated_at = CURRENT_TIMESTAMP WHERE endpoint_id = ?")
          .param(endpointId).update();
      for (JsonNode p : projects) {
        long gitlabId = id(p, "id");
        String path = text(p, "path_with_namespace");
        String status = endpoint.inScope(path) ? "ACTIVE" : "EXCLUDED";
        if (jdbc.sql("UPDATE gitlab_project SET path_with_namespace = ?, status = ?, updated_at = CURRENT_TIMESTAMP "
            + "WHERE endpoint_id = ? AND gitlab_project_id = ?").params(path, status, endpointId, gitlabId).update() == 0) {
          jdbc.sql("INSERT INTO gitlab_project (endpoint_id, gitlab_project_id, path_with_namespace, status) "
              + "VALUES (?, ?, ?, ?)").params(endpointId, gitlabId, path, status).update();
        }
      }
      return jdbc.sql("SELECT id FROM gitlab_project WHERE endpoint_id = ? AND status = 'ACTIVE' ORDER BY id")
          .param(endpointId).query(Long.class).list();
    });
  }
}
