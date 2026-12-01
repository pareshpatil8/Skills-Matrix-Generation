package com.smg.identity;

import java.util.List;
import java.util.Locale;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Identity resolution (PR-F002). The stable key is the GitLab user id per endpoint. An alias becomes VERIFIED
 * automatically only when exactly one GitLab profile carries it; everything else (an email claimed by two users, a
 * name-only match, a Sonar SCM author) stays UNVERIFIED for review and earns no credit until a manager verifies it.
 */
@Component
class IdentityResolver {
  static final String EMAIL = "EMAIL";
  static final String SONAR = "SONAR_AUTHOR";
  private static final int MAX_ALIAS = 320;

  private final JdbcClient jdbc;

  IdentityResolver(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /** Upserts the developer of a GitLab user object; null when it has no numeric id (deleted or ghost user). */
  Long developer(long endpointId, JsonNode user) {
    JsonNode id = user.path("id");
    if (!id.isIntegralNumber()) {
      return null;
    }
    String username = cut(str(user, "username"), "user-" + id.asLong());
    String name = cut(str(user, "name"), username);
    List<Long> found = jdbc.sql("SELECT id FROM developer WHERE endpoint_id = ? AND gitlab_user_id = ?")
        .params(endpointId, id.asLong()).query(Long.class).list();
    if (found.isEmpty()) {
      jdbc.sql("INSERT INTO developer (endpoint_id, gitlab_user_id, username, display_name) VALUES (?, ?, ?, ?)")
          .params(endpointId, id.asLong(), username, name).update();
      return developer(endpointId, user);
    }
    long dev = found.get(0);
    jdbc.sql("UPDATE developer SET username = ?, display_name = ?, updated_at = CURRENT_TIMESTAMP "
        + "WHERE id = ? AND (username <> ? OR display_name <> ?)").params(username, name, dev, username, name).update();
    for (String field : List.of("public_email", "email")) {
      String email = email(str(user, field));
      if (email != null) {
        claim(dev, email);
      }
    }
    return dev;
  }

  /** GitLab says {@code email} is on this developer's profile. */
  private void claim(long dev, String email) {
    if (jdbc.sql("UPDATE developer_alias SET basis = 'GITLAB_PROFILE' WHERE alias_type = 'EMAIL' AND alias_value = ? "
        + "AND developer_id = ? AND reviewed_by IS NULL").params(email, dev).update() == 0
        && rows(EMAIL, email, dev) == 0) {
      insert(dev, EMAIL, email, "GITLAB_PROFILE", null);
    }
    reconcile(EMAIL, email);
  }

  /**
   * Re-derives automatic verification of a value. Manual decisions are final: a manually VERIFIED value is left alone
   * and reviewed rows never change. One unreviewed profile claimant is VERIFIED (and obsolete suggestions go); two or
   * more are all UNVERIFIED as ambiguous.
   */
  void reconcile(String type, String value) {
    if (jdbc.sql("SELECT COUNT(*) FROM developer_alias WHERE alias_type = ? AND alias_value = ? "
        + "AND verification = 'VERIFIED' AND reviewed_by IS NOT NULL").params(type, value).query(Long.class).single() > 0) {
      return;
    }
    String claims = " WHERE alias_type = ? AND alias_value = ? AND basis = 'GITLAB_PROFILE' AND reviewed_by IS NULL";
    List<Long> claimants = jdbc.sql("SELECT id FROM developer_alias" + claims).params(type, value)
        .query(Long.class).list();
    if (claimants.size() == 1) {
      jdbc.sql("UPDATE developer_alias SET verification = 'VERIFIED', verified_key = ?, ambiguity_reason = NULL "
          + "WHERE id = ?").params(type + ":" + value, claimants.get(0)).update();
      jdbc.sql("DELETE FROM developer_alias WHERE alias_type = ? AND alias_value = ? AND basis <> 'GITLAB_PROFILE' "
          + "AND reviewed_by IS NULL").params(type, value).update();
    } else if (!claimants.isEmpty()) {
      jdbc.sql("UPDATE developer_alias SET verification = 'UNVERIFIED', verified_key = NULL, ambiguity_reason = ?"
          + claims).params("email on " + claimants.size() + " GitLab profiles", type, value).update();
    }
  }

  /**
   * A commit names this email. Unknown emails become a review item: attached to developers with the same display
   * name (a suggestion only), or to nobody.
   */
  void sightEmail(String email, String name) {
    if (rows(EMAIL, email) > 0) {
      return;
    }
    List<Long> byName = jdbc.sql("SELECT id FROM developer WHERE status = 'ACTIVE' AND LOWER(display_name) = ?")
        .param(name.toLowerCase(Locale.ROOT)).query(Long.class).list();
    if (byName.isEmpty()) {
      insert(null, EMAIL, email, "SIGHTING", "no GitLab profile has this email");
    }
    for (long dev : byName) {
      insert(dev, EMAIL, email, "NAME_MATCH", "name-only match (" + byName.size() + " candidate(s))");
    }
  }

  /** A Sonar issue names this SCM author: never verified automatically, at most suggested via a verified email. */
  void sightSonar(String author) {
    if (rows(SONAR, author) > 0) {
      return;
    }
    Long owner = jdbc.sql("SELECT developer_id FROM developer_alias WHERE verified_key = ?").param(EMAIL + ":" + author)
        .query(Long.class).optional().orElse(null);
    insert(owner, SONAR, author, owner == null ? "SIGHTING" : "EMAIL_MATCH",
        owner == null ? "SCM blame author, no verified match" : "SCM blame author matches a verified email");
  }

  private long rows(String type, String value) {
    return jdbc.sql("SELECT COUNT(*) FROM developer_alias WHERE alias_type = ? AND alias_value = ?").params(type, value)
        .query(Long.class).single();
  }

  private long rows(String type, String value, long dev) {
    return jdbc.sql("SELECT COUNT(*) FROM developer_alias WHERE alias_type = ? AND alias_value = ? AND developer_id = ?")
        .params(type, value, dev).query(Long.class).single();
  }

  void insert(Long dev, String type, String value, String basis, String reason) {
    jdbc.sql("INSERT INTO developer_alias (developer_id, alias_type, alias_value, verification, basis, ambiguity_reason) "
        + "VALUES (?, ?, ?, 'UNVERIFIED', ?, ?)").params(dev, type, value, basis, reason).update();
  }

  /** Trimmed text of a string field, or "" when absent, blank or not a string. */
  static String str(JsonNode node, String field) {
    JsonNode v = node.path(field);
    return v.isString() ? v.asString().strip() : "";
  }

  /** Lower-cased alias value, or null when blank, too long or (for emails) not shaped like one. */
  static String email(String raw) {
    String v = alias(raw);
    return v != null && v.indexOf('@') > 0 ? v : null;
  }

  static String alias(String raw) {
    String v = raw.toLowerCase(Locale.ROOT);
    return v.isEmpty() || v.length() > MAX_ALIAS ? null : v;
  }

  private static String cut(String v, String fallback) {
    return v.isEmpty() ? fallback : v.substring(0, Math.min(255, v.length()));
  }
}
