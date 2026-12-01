package com.smg.source;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Base-URL rules for source endpoints (threat rows 22, 24): https by default, egress host allowlist. Only the dev and
 * test profiles may start with an empty allowlist (R1 Sev2).
 */
@Component
public class SourceUrlPolicy {
  private final boolean allowPlaintext;
  private final Set<String> allowedHosts;

  SourceUrlPolicy(@Value("${smg.sources.allow-plaintext-http:false}") boolean allowPlaintext,
      @Value("${smg.sources.allowed-hosts:}") String[] allowedHosts, Environment env) {
    this.allowPlaintext = allowPlaintext;
    this.allowedHosts = Arrays.stream(allowedHosts).map(h -> h.trim().toLowerCase(Locale.ROOT))
        .filter(h -> !h.isEmpty()).collect(Collectors.toSet());
    if (this.allowedHosts.isEmpty() && !env.acceptsProfiles(Profiles.of("dev", "test"))) {
      throw new IllegalStateException("smg.sources.allowed-hosts (SMG_SOURCES_ALLOWED_HOSTS) must list the source hosts");
    }
  }

  /** Returns the canonical URL (lower-case scheme and host, no trailing slash) or throws 400. */
  public String check(String raw) {
    URI u;
    try {
      u = new URI(raw.trim());
    } catch (URISyntaxException e) {
      throw bad("Base URL is not a valid URL");
    }
    String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
    if (!(scheme.equals("https") || allowPlaintext && scheme.equals("http"))) {
      throw bad(allowPlaintext ? "Base URL must use https or http" : "Base URL must use https");
    }
    if (u.getHost() == null || u.getUserInfo() != null || u.getQuery() != null || u.getFragment() != null) {
      throw bad("Base URL must be scheme://host[:port][/path] without credentials, query or fragment");
    }
    String host = u.getHost().toLowerCase(Locale.ROOT);
    if (!allowedHosts.isEmpty() && !allowedHosts.contains(host)) {
      throw bad("Host is not on the egress allowlist (smg.sources.allowed-hosts)");
    }
    return scheme + "://" + host + (u.getPort() == -1 ? "" : ":" + u.getPort()) + u.getRawPath().replaceAll("/+$", "");
  }

  private static ResponseStatusException bad(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }
}
