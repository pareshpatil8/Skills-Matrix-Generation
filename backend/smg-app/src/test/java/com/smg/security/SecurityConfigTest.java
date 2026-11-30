package com.smg.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.app.SmgApplication;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.session.web.http.CookieSerializer;

/**
 * Bean factory methods run once per cached test context, so they are checked here directly (and the filter chain in a
 * fresh context): otherwise a mutation of the configuration would never be observed.
 */
class SecurityConfigTest {
  final SecurityConfig config = new SecurityConfig();

  @Test
  void sessionCookieIsSecureHttpOnlyStrict() {
    MockHttpServletResponse res = new MockHttpServletResponse();
    config.cookieSerializer().writeCookieValue(new CookieSerializer.CookieValue(new MockHttpServletRequest(), res, "id"));
    assertThat(res.getHeader("Set-Cookie")).contains("Secure", "HttpOnly", "SameSite=Strict");
  }

  @Test
  void csrfCookieIsSecureStrictAndReadableByTheSpa() {
    MockHttpServletRequest req = new MockHttpServletRequest();
    MockHttpServletResponse res = new MockHttpServletResponse();
    var repo = config.csrfTokenRepository();
    repo.saveToken(repo.generateToken(req), req, res);
    Cookie cookie = res.getCookie("XSRF-TOKEN");
    assertThat(cookie.getSecure()).isTrue();
    assertThat(cookie.isHttpOnly()).isFalse();
    assertThat(cookie.getAttribute("SameSite")).isEqualTo("Strict");
  }

  @Test
  void accountStatusIsCheckedOnlyAfterThePassword() {
    String hash = PasswordEncoderFactories.createDelegatingPasswordEncoder().encode("Right-Passw0rd!");
    AuthenticationManager manager = config.authenticationManager(name -> User.withUsername(name).password(hash)
        .accountLocked(name.equals("locked")).disabled(name.equals("disabled")).authorities("X").build());
    assertThatThrownBy(() -> manager.authenticate(token("locked", "Wrong-Passw0rd!"))).isInstanceOf(BadCredentialsException.class);
    assertThatThrownBy(() -> manager.authenticate(token("locked", "Right-Passw0rd!"))).isInstanceOf(LockedException.class);
    assertThatThrownBy(() -> manager.authenticate(token("disabled", "Right-Passw0rd!"))).isInstanceOf(DisabledException.class);
    assertThat(manager.authenticate(token("ok", "Right-Passw0rd!")).isAuthenticated()).isTrue();
  }

  static UsernamePasswordAuthenticationToken token(String user, String password) {
    return UsernamePasswordAuthenticationToken.unauthenticated(user, password);
  }

  @Test
  void freshContextInstallsTheCsrfProtectedFilterChain() {
    try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(SmgApplication.class).run(
        "--spring.profiles.active=test", "--server.port=0", "--spring.main.banner-mode=off",
        "--spring.datasource.url=jdbc:h2:mem:security-config-test;MODE=Oracle;DB_CLOSE_DELAY=-1")) {
      assertThat(ctx.getBean(FilterChainProxy.class).getFilterChains())
          .singleElement().satisfies(chain -> {
            assertThat(chain.getFilters()).hasAtLeastOneElementOfType(CsrfFilter.class)
                .anyMatch(f -> f.getClass().getName().startsWith(SecurityConfig.class.getName())) // eager CSRF cookie
                .noneMatch(f -> f instanceof UsernamePasswordAuthenticationFilter); // not Spring's fallback chain
          });
    }
  }
}
