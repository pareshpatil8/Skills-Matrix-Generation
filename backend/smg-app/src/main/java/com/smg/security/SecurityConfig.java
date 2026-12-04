package com.smg.security;

import com.smg.app.SpaController;
import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeIn;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AccountStatusUserDetailsChecker;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.session.ChangeSessionIdAuthenticationStrategy;
import org.springframework.security.web.authentication.session.CompositeSessionAuthenticationStrategy;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfAuthenticationStrategy;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.session.web.http.DefaultCookieSerializer;

/**
 * Deny by default: everything needs a session except login and health. Cookie session (Spring Session JDBC, DEC-005),
 * SPA CSRF (XSRF-TOKEN cookie echoed as X-XSRF-TOKEN header), permissions enforced by {@code @PreAuthorize}.
 */
@Configuration
@EnableMethodSecurity
@SecurityScheme(name = "session", type = SecuritySchemeType.APIKEY, in = SecuritySchemeIn.COOKIE, paramName = "SESSION",
    description = "Server-side session cookie from POST /api/v1/auth/login")
@SecurityScheme(name = "csrf", type = SecuritySchemeType.APIKEY, in = SecuritySchemeIn.HEADER, paramName = "X-XSRF-TOKEN",
    description = "Value of the XSRF-TOKEN cookie; required on POST/PUT/PATCH/DELETE")
@OpenAPIDefinition(security = {@SecurityRequirement(name = "session"), @SecurityRequirement(name = "csrf")})
class SecurityConfig {
  static final String LOGIN = "/api/v1/auth/login";
  /** Authenticated by the per-endpoint webhook secret (T09), not by session or CSRF token. */
  static final String WEBHOOK = "/api/v1/webhooks/gitlab/*";

  /** Strict CSP for the API and the SPA (ZAP 10038): no inline script, eval or other origin; inline styles only because Angular injects component styles as style elements. */
  static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
      + "connect-src 'self'; font-src 'self'; object-src 'none'; base-uri 'self'; frame-ancestors 'none'; "
      + "form-action 'self'";

  /** Forces the deferred CSRF token so the SPA receives the XSRF-TOKEN cookie on its first request. */
  private static final Filter LOAD_CSRF_TOKEN = (req, res, chain) -> {
    ((CsrfToken) req.getAttribute(CsrfToken.class.getName())).getToken();
    chain.doFilter(req, res);
  };

  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

  @Bean
  PasswordEncoder passwordEncoder() {
    return PasswordEncoderFactories.createDelegatingPasswordEncoder();
  }

  @Bean
  CookieCsrfTokenRepository csrfTokenRepository() {
    CookieCsrfTokenRepository repo = CookieCsrfTokenRepository.withHttpOnlyFalse(); // the SPA must read it
    repo.setCookieCustomizer(c -> c.secure(true).sameSite("Strict"));
    return repo;
  }

  /** Session cookie: HttpOnly is the serializer default; Secure and SameSite=Strict set here for every deployment mode. */
  @Bean
  DefaultCookieSerializer cookieSerializer() {
    DefaultCookieSerializer serializer = new DefaultCookieSerializer();
    serializer.setUseSecureCookie(true);
    serializer.setSameSite("Strict");
    return serializer;
  }

  @Bean
  SecurityContextRepository securityContextRepository() {
    return new HttpSessionSecurityContextRepository();
  }

  /** On login: new session id (fixation) and new CSRF token. */
  @Bean
  SessionAuthenticationStrategy sessionAuthenticationStrategy(CookieCsrfTokenRepository csrf) {
    return new CompositeSessionAuthenticationStrategy(
        List.of(new ChangeSessionIdAuthenticationStrategy(), new CsrfAuthenticationStrategy(csrf)));
  }

  @Bean
  AuthenticationManager authenticationManager(UserDetailsService users) {
    DaoAuthenticationProvider provider = new DaoAuthenticationProvider(users); // default encoder: delegating, as below
    provider.setPreAuthenticationChecks(user -> { }); // status checked after the hash: no timing oracle
    provider.setPostAuthenticationChecks(new AccountStatusUserDetailsChecker());
    return new ProviderManager(provider);
  }

  @Bean
  SecurityFilterChain filterChain(HttpSecurity http, CookieCsrfTokenRepository csrf, SecurityContextRepository context,
      DeniedHandler denied) throws Exception {
    return http
        .authorizeHttpRequests(a -> a
            .requestMatchers(HttpMethod.POST, LOGIN).permitAll()
            .requestMatchers(HttpMethod.POST, WEBHOOK).permitAll()
            .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
            .requestMatchers(HttpMethod.GET, SpaController.ROUTES).permitAll() // SPA shell and routes
            .requestMatchers(HttpMethod.GET, "/*.*", "/media/**").permitAll() // hashed SPA assets
            .anyRequest().authenticated())
        .headers(h -> h.contentSecurityPolicy(c -> c.policyDirectives(CSP)))
        .csrf(c -> c.spa().csrfTokenRepository(csrf).ignoringRequestMatchers(WEBHOOK))
        .addFilterAfter(LOAD_CSRF_TOKEN, CsrfFilter.class)
        .securityContext(s -> s.securityContextRepository(context))
        .exceptionHandling(e -> e
            .authenticationEntryPoint((req, res, ex) -> problem(res, 401, "Unauthorized", "Authentication required"))
            .accessDeniedHandler(denied))
        .requestCache(AbstractHttpConfigurer::disable) // no session for anonymous requests
        .formLogin(AbstractHttpConfigurer::disable)
        .httpBasic(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable) // AuthController owns logout (audited)
        .build();
  }

  /** RFC 9457 body for responses written outside Spring MVC; only constant texts are passed in. */
  static void problem(HttpServletResponse res, int status, String title, String detail) throws IOException {
    res.setStatus(status);
    res.setContentType("application/problem+json");
    res.getWriter().write("{\"type\":\"about:blank\",\"title\":\"" + title + "\",\"status\":" + status
        + ",\"detail\":\"" + detail + "\"}");
  }
}
