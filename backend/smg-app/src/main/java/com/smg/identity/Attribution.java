package com.smg.identity;

import static com.smg.identity.IdentityResolver.EMAIL;
import static com.smg.identity.IdentityResolver.SONAR;
import static com.smg.identity.IdentityResolver.str;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Derives contribution links of one source_object_version (PR-F021, DRD §38.2). Each role is its own row, with
 * provenance and confidence. GitLab user objects link a developer directly; commit emails and Sonar authors link an
 * alias, which is credited only while a VERIFIED alias owns it. Caller supplies the transaction.
 */
@Component
class Attribution {
  enum Role { AUTHOR, CO_AUTHOR, COMMITTER, REVIEWER, APPROVER, MERGER, PIPELINE_TRIGGER, SONAR_AUTHOR }

  enum Provenance { GITLAB_USER, COMMIT_METADATA, ORIGINAL_COMMIT, CO_AUTHOR_TRAILER, CHERRY_PICK, SCM_BLAME }

  private record Link(Role role, Provenance provenance, String confidence, Long developerId, String actorKey,
      String reason) {}

  private record Version(String objectType, long endpointId, String payload) {}

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Pattern CO_AUTHOR = Pattern.compile("(?im)^co-authored-by:[ \\t]*([^<\\r\\n]*)<([^<>\\s]+)>[ \\t]*$");
  private static final String CHERRY_PICK = "(cherry picked from commit ";

  private final JdbcClient jdbc;
  private final IdentityResolver resolver;

  Attribution(JdbcClient jdbc, IdentityResolver resolver) {
    this.jdbc = jdbc;
    this.resolver = resolver;
  }

  /** Links of one version, once: returns the number of links written (0 when already attributed). */
  int attribute(long versionId) {
    if (jdbc.sql("SELECT COUNT(*) FROM attribution_state WHERE object_version_id = ?").param(versionId)
        .query(Long.class).single() > 0) {
      return 0;
    }
    Version v = jdbc.sql("SELECT o.object_type, o.endpoint_id, v.payload_json FROM source_object_version v "
        + "JOIN source_object o ON o.id = v.source_object_id WHERE v.id = ?").param(versionId)
        .query((rs, n) -> new Version(rs.getString(1), rs.getLong(2), rs.getString(3))).single();
    JsonNode p = JSON.readTree(v.payload());
    Map<String, Link> links = new LinkedHashMap<>();
    switch (v.objectType()) {
      case "MERGE_REQUEST" -> mergeRequest(v.endpointId(), p, links);
      case "COMMIT" -> commit(p, Provenance.COMMIT_METADATA, links);
      case "PIPELINE" -> user(links, resolver.developer(v.endpointId(), p.path("pipeline").path("user")),
          Role.PIPELINE_TRIGGER, "1.00", null);
      case "SONAR_ISSUE" -> sonar(p.path("issue"), links);
      default -> { } // measures, branches, Sonar PRs: no person
    }
    for (Link l : links.values()) {
      jdbc.sql("INSERT INTO contribution_link (object_version_id, developer_id, actor_key, role, provenance, confidence, "
          + "ambiguity_reason) VALUES (?, ?, ?, ?, ?, ?, ?)").params(versionId, l.developerId(), l.actorKey(),
          l.role().name(), l.provenance().name(), new BigDecimal(l.confidence()), l.reason()).update();
    }
    jdbc.sql("INSERT INTO attribution_state (object_version_id, link_count) VALUES (?, ?)")
        .params(versionId, links.size()).update();
    return links.size();
  }

  /**
   * MR author, merger, reviewers (non-system notes by anyone but the author) and approvers other than the author. A squash merge hides the
   * implementers, so the MR's original commits are credited as such; without them the author link is weaker.
   */
  private void mergeRequest(long endpoint, JsonNode p, Map<String, Link> links) {
    JsonNode mr = p.path("merge_request");
    boolean squash = mr.path("squash").asBoolean();
    boolean lineage = !p.path("commits").isEmpty();
    Long author = resolver.developer(endpoint, mr.path("author"));
    boolean unknownLineage = squash && !lineage;
    user(links, author, Role.AUTHOR, unknownLineage ? "0.60" : "1.00",
        unknownLineage ? "squash merge, original commits unavailable" : null);
    if (squash) {
      for (JsonNode c : p.path("commits")) {
        commit(c, Provenance.ORIGINAL_COMMIT, links);
      }
    }
    if ("merged".equals(str(mr, "state"))) {
      JsonNode mergeUser = mr.path("merge_user");
      user(links, resolver.developer(endpoint, mergeUser.isObject() ? mergeUser : mr.path("merged_by")), Role.MERGER,
          "1.00", null);
    }
    for (JsonNode discussion : p.path("discussions")) {
      for (JsonNode note : discussion.path("notes")) {
        Long reviewer = note.path("system").asBoolean() ? null : resolver.developer(endpoint, note.path("author"));
        user(links, reviewer == null || reviewer.equals(author) ? null : reviewer, Role.REVIEWER, "1.00", null);
      }
    }
    for (JsonNode approval : p.path("approvals").path("approved_by")) { // self-approval earns no APPROVER credit
      Long approver = resolver.developer(endpoint, approval.path("user"));
      user(links, approver == null || approver.equals(author) ? null : approver, Role.APPROVER, "1.00", null);
    }
  }

  /** Author, a different committer, and co-authors from trailers. A cherry-pick keeps its author at lower confidence. */
  private void commit(JsonNode c, Provenance provenance, Map<String, Link> links) {
    String message = str(c, "message");
    boolean cherryPick = message.contains(CHERRY_PICK);
    Provenance basis = cherryPick ? Provenance.CHERRY_PICK : provenance;
    String confidence = cherryPick ? "0.60" : "0.90";
    String reason = cherryPick ? "cherry-pick, original authorship unverified" : null;
    String author = IdentityResolver.email(str(c, "author_email"));
    email(links, author, str(c, "author_name"), Role.AUTHOR, basis, confidence, reason);
    String committer = IdentityResolver.email(str(c, "committer_email"));
    email(links, committer == null || committer.equals(author) ? null : committer, str(c, "committer_name"),
        Role.COMMITTER, basis, confidence, reason);
    Matcher m = CO_AUTHOR.matcher(message);
    while (m.find()) {
      String coAuthor = IdentityResolver.email(m.group(2));
      email(links, coAuthor == null || coAuthor.equals(author) ? null : coAuthor, m.group(1).strip(), Role.CO_AUTHOR,
          Provenance.CO_AUTHOR_TRAILER, "0.50", "self-declared trailer");
    }
  }

  private void sonar(JsonNode issue, Map<String, Link> links) {
    String author = IdentityResolver.alias(str(issue, "author"));
    if (author != null) {
      resolver.sightSonar(author);
      add(links, new Link(Role.SONAR_AUTHOR, Provenance.SCM_BLAME, "0.30", null, SONAR + ":" + author,
          "SCM blame, not proof of introducing the issue"));
    }
  }

  private static void user(Map<String, Link> links, Long developer, Role role, String confidence, String reason) {
    if (developer != null) {
      add(links, new Link(role, Provenance.GITLAB_USER, confidence, developer, "DEV:" + developer, reason));
    }
  }

  private void email(Map<String, Link> links, String email, String name, Role role, Provenance provenance,
      String confidence, String reason) {
    if (email != null) {
      resolver.sightEmail(email, name);
      add(links, new Link(role, provenance, confidence, null, EMAIL + ":" + email, reason));
    }
  }

  private static void add(Map<String, Link> links, Link l) {
    links.putIfAbsent(l.role() + "|" + l.provenance() + "|" + l.actorKey(), l);
  }
}
