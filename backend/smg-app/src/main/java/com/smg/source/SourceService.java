package com.smg.source;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.FAILURE;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import com.smg.ingest.gitlab.GitLabCollector;
import java.util.List;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * GitLab / SonarQube endpoints (PR-F001, UI-11). Binding a credential alias to a URL (create, URL change, alias change)
 * needs the plaintext secret in the same request, so nobody can send a stored secret to a host of their choice (threat
 * row 22).
 */
@Service
class SourceService {
  enum Kind { GITLAB, SONARQUBE }

  /** {@code plaintextHttp} is the UI warning flag. */
  record View(long id, Kind kind, String name, String baseUrl, Long credentialAliasId, String credentialAlias,
      boolean enabled, boolean plaintextHttp, List<String> projectInclude, List<String> projectExclude) {}

  private record Row(long id, Kind kind, String name, String baseUrl, Long credentialAliasId, String credentialAlias,
      boolean enabled, String projectInclude, String projectExclude) {}

  /** Group or project path: lower-case segments separated by "/" (what GitLab discovery matches as path prefixes). */
  private static final Pattern RULE = Pattern.compile("[a-z0-9_][a-z0-9_.-]*(/[a-z0-9_][a-z0-9_.-]*)*");
  /** The project_include/project_exclude column size (V8). */
  private static final int MAX_SCOPE = 4000;

  private static final String SELECT = "SELECT e.id, e.kind, e.name, e.base_url, e.credential_alias_id, "
      + "c.alias AS credential_alias, e.enabled, e.project_include, e.project_exclude FROM source_endpoint e "
      + "LEFT JOIN credential_alias c ON c.id = e.credential_alias_id";

  private final JdbcClient jdbc;
  private final AuditService audit;
  private final CredentialService credentials;
  private final SourceUrlPolicy policy;
  private final SourceConnectionTester tester;

  SourceService(JdbcClient jdbc, AuditService audit, CredentialService credentials, SourceUrlPolicy policy,
      SourceConnectionTester tester) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.credentials = credentials;
    this.policy = policy;
    this.tester = tester;
  }

  List<View> list() {
    return jdbc.sql(SELECT + " ORDER BY e.name").query(Row.class).list().stream().map(SourceService::view).toList();
  }

  View get(long id) {
    return view(row(id));
  }

  @Transactional
  long create(Kind kind, String name, String baseUrl, Long aliasId, String secret, boolean enabled, String actor) {
    String url = policy.check(baseUrl);
    bind(aliasId, secret, true, actor);
    try {
      jdbc.sql("INSERT INTO source_endpoint (kind, name, base_url, credential_alias_id, enabled) VALUES (?, ?, ?, ?, ?)")
          .params(kind.name(), name, url, aliasId, enabled ? 1 : 0).update();
    } catch (DuplicateKeyException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "A source with this name or kind and URL already exists");
    }
    audit.record(CONFIG, "SOURCE_CREATED", SUCCESS, actor, "SOURCE", name, url);
    return jdbc.sql("SELECT id FROM source_endpoint WHERE name = ?").param(name).query(Long.class).single();
  }

  /** Every changed field is audited old to new, one row per field (each fits the 400-character reason). */
  @Transactional
  void update(long id, String name, String baseUrl, Long aliasId, String secret, boolean enabled, String actor) {
    Row old = row(id);
    String url = policy.check(baseUrl);
    boolean moved = !url.equals(old.baseUrl());
    if (moved && aliasId == null) {
      throw bad("Changing the base URL requires the credential alias and its secret");
    }
    bind(aliasId, secret, moved || !Objects.equals(aliasId, old.credentialAliasId()), actor);
    try {
      jdbc.sql("UPDATE source_endpoint SET name = ?, base_url = ?, credential_alias_id = ?, enabled = ?, "
              + "updated_at = CURRENT_TIMESTAMP, row_version = row_version + 1 WHERE id = ?")
          .params(name, url, aliasId, enabled ? 1 : 0, id).update();
    } catch (DuplicateKeyException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "A source with this name or kind and URL already exists");
    }
    List<String> changes = Stream.of(change("name", old.name(), name), change("baseUrl", old.baseUrl(), url),
        change("credentialAliasId", old.credentialAliasId(), aliasId), change("enabled", old.enabled(), enabled))
        .filter(Objects::nonNull).toList();
    if (changes.isEmpty()) {
      audit.record(CONFIG, "SOURCE_UPDATED", SUCCESS, actor, "SOURCE", name, null);
    }
    changes.forEach(c -> audit.record(CONFIG, "SOURCE_UPDATED", SUCCESS, actor, "SOURCE", name, c));
  }

  /**
   * Replaces the GitLab project scope (PR-F003). Rules are normalised like discovery reads them (trimmed, lower-case,
   * no trailing "/", blanks and duplicates dropped); an empty include list means every visible project.
   */
  @Transactional
  void updateScope(long id, List<String> include, List<String> exclude, String actor) {
    Row old = row(id);
    if (old.kind() != Kind.GITLAB) {
      throw bad("Project scope applies to GitLab sources only");
    }
    String in = rules(include);
    String out = rules(exclude);
    jdbc.sql("UPDATE source_endpoint SET project_include = ?, project_exclude = ?, updated_at = CURRENT_TIMESTAMP, "
        + "row_version = row_version + 1 WHERE id = ?").params(in, out, id).update();
    Stream.of(scopeChange("projectInclude", split(old.projectInclude()), in),
        scopeChange("projectExclude", split(old.projectExclude()), out)).filter(Objects::nonNull)
        .forEach(c -> audit.record(CONFIG, "SOURCE_SCOPE_UPDATED", SUCCESS, actor, "SOURCE", old.name(), c));
  }

  private static String rules(List<String> raw) {
    List<String> rules = raw.stream().map(r -> r.trim().toLowerCase(Locale.ROOT).replaceAll("/+$", ""))
        .filter(r -> !r.isEmpty()).distinct().toList();
    if (!rules.stream().allMatch(r -> RULE.matcher(r).matches())) {
      throw bad("Scope rules must be group or project paths such as group/subgroup");
    }
    String joined = String.join(",", rules);
    if (joined.length() > MAX_SCOPE) {
      throw bad("Scope rules are too long (at most " + MAX_SCOPE + " characters in total)");
    }
    return joined;
  }

  private static List<String> split(String setting) {
    return setting == null ? List.of() : Arrays.stream(setting.split("[,\\n]")).map(String::trim)
        .filter(r -> !r.isEmpty()).toList();
  }

  /** Rule count and SHA-256 of the list on each side: any length fits the 400-character audit reason. */
  private static String scopeChange(String field, List<String> from, String to) {
    List<String> next = split(to);
    return from.equals(next) ? null : field + " " + summary(from) + " -> " + summary(next);
  }

  private static String summary(List<String> rules) {
    return rules.size() + " rules sha256:" + GitLabCollector.digest("SHA-256", String.join(",", rules));
  }

  private static String change(String field, Object from, Object to) {
    return Objects.equals(from, to) ? null : field + " " + from + " -> " + to;
  }

  @Transactional
  void delete(long id, String actor) {
    Row old = row(id);
    jdbc.sql("DELETE FROM source_endpoint WHERE id = ?").param(id).update();
    audit.record(CONFIG, "SOURCE_DELETED", SUCCESS, actor, "SOURCE", old.name(), null);
  }

  /** Not transactional on purpose: no DB connection is held during the outbound calls. */
  SourceConnectionTester.Result test(long id, String actor) {
    Row e = row(id);
    String secret = e.credentialAliasId() == null ? null : credentials.secret(e.credentialAliasId());
    SourceConnectionTester.Result result = tester.test(e.kind(), e.baseUrl(), secret);
    audit.record(CONFIG, "SOURCE_TESTED", result.ok() ? SUCCESS : FAILURE, actor, "SOURCE", e.name(),
        result.ok() ? null : result.error().name());
    return result;
  }

  private Row row(long id) {
    return jdbc.sql(SELECT + " WHERE e.id = ?").param(id).query(Row.class).optional()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown source"));
  }

  /** A given secret is re-encrypted into the alias (audited as a rotation); {@code rebinding} makes it mandatory. */
  private void bind(Long aliasId, String secret, boolean rebinding, String actor) {
    boolean hasSecret = secret != null && !secret.isBlank();
    if (aliasId == null) {
      if (hasSecret) {
        throw bad("A secret needs a credential alias");
      }
      return;
    }
    if (!credentials.exists(aliasId)) {
      throw bad("Unknown credential alias");
    }
    if (hasSecret) {
      credentials.rotate(aliasId, secret, actor);
    } else if (rebinding) {
      throw bad("Binding a credential alias to a base URL requires its secret");
    }
  }

  private static ResponseStatusException bad(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }

  private static View view(Row r) {
    return new View(r.id(), r.kind(), r.name(), r.baseUrl(), r.credentialAliasId(), r.credentialAlias(), r.enabled(),
        r.baseUrl().startsWith("http:"), split(r.projectInclude()), split(r.projectExclude()));
  }
}
