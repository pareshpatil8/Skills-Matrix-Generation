package com.smg.app;

import io.swagger.v3.oas.annotations.Hidden;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * SPA fallback (PR-F045): client-side routes are served index.html. Server prefixes keep their own 401/404 behavior.
 * The same patterns are anonymous in SecurityConfig (the login page must load before a session exists).
 */
@Hidden
@Controller
public class SpaController {
  private static final String SEGMENT = "{p:^(?!api$|actuator$|v3$|swagger-ui$)[^.]*}";
  /** Client routes (GET only). */
  public static final String[] ROUTES = {"/", "/" + SEGMENT, "/" + SEGMENT + "/**"};

  @GetMapping({"/", "/" + SEGMENT, "/" + SEGMENT + "/**"})
  String route() {
    return "forward:/index.html";
  }
}
