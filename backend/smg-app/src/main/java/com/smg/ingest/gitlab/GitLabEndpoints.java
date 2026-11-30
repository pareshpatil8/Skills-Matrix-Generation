package com.smg.ingest.gitlab;

import com.smg.ingest.gitlab.GitLabException.Kind;
import com.smg.source.CredentialService;
import com.smg.source.SourceUrlPolicy;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.LongFunction;
import java.util.function.UnaryOperator;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Opens a configured GitLab endpoint: re-checked URL policy, decrypted token, project scope (PR-F003). */
@Component
class GitLabEndpoints {
  record Endpoint(long id, List<String> include, List<String> exclude, GitLabClient client) {
    /** Rules are path prefixes: a group covers its subgroups and projects. Exclusion wins. */
    boolean inScope(String path) {
      String p = path.toLowerCase(Locale.ROOT);
      return (include.isEmpty() || matches(include, p)) && !matches(exclude, p);
    }

    private static boolean matches(List<String> rules, String path) {
      return rules.stream().anyMatch(r -> path.equals(r) || path.startsWith(r + "/"));
    }
  }

  private record Row(String kind, String baseUrl, Long credentialAliasId, boolean enabled, String projectInclude,
      String projectExclude) {}

  private final JdbcClient jdbc;
  private final LongFunction<String> secrets;
  private final UnaryOperator<String> urlPolicy;
  private final Duration timeout;
  private final GitLabClient.Sleeper sleeper;

  @Autowired
  GitLabEndpoints(DataSource dataSource, CredentialService credentials, SourceUrlPolicy policy,
      @Value("${smg.sources.timeout:10s}") Duration timeout) {
    this(dataSource, credentials::secret, policy::check, timeout, GitLabClient.Sleeper.REAL);
  }

  GitLabEndpoints(DataSource dataSource, LongFunction<String> secrets, UnaryOperator<String> urlPolicy,
      Duration timeout, GitLabClient.Sleeper sleeper) {
    this.jdbc = JdbcClient.create(dataSource);
    this.secrets = secrets;
    this.urlPolicy = urlPolicy;
    this.timeout = timeout;
    this.sleeper = sleeper;
  }

  /** Unknown, disabled, non-GitLab, credential-less or no longer policy-compliant endpoints are NOT_CONFIGURED. */
  Endpoint open(long endpointId) {
    Row row = jdbc.sql("SELECT kind, base_url, credential_alias_id, enabled, project_include, project_exclude "
        + "FROM source_endpoint WHERE id = ?").param(endpointId).query(Row.class).optional().orElse(null);
    if (row == null || !row.kind().equals("GITLAB") || !row.enabled() || row.credentialAliasId() == null) {
      throw new GitLabException(Kind.NOT_CONFIGURED, 0);
    }
    String base;
    try {
      base = urlPolicy.apply(row.baseUrl()); // the allowlist or the http flag may have changed since it was saved
    } catch (ResponseStatusException e) {
      throw new GitLabException(Kind.NOT_CONFIGURED, 0);
    }
    return new Endpoint(endpointId, rules(row.projectInclude()), rules(row.projectExclude()),
        new GitLabClient(base, secrets.apply(row.credentialAliasId()), timeout, sleeper));
  }

  private static List<String> rules(String setting) {
    return setting == null ? List.of() : Arrays.stream(setting.split("[,\\n]"))
        .map(r -> r.trim().toLowerCase(Locale.ROOT).replaceAll("/+$", "")).filter(r -> !r.isEmpty()).toList();
  }
}
