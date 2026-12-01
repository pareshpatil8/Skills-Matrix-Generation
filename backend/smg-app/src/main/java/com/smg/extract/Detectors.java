package com.smg.extract;

import com.smg.extract.ChangeSet.FileChange;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Deterministic, taxonomy-neutral technical facts of a changed file (CR-07): technologies from extension, build and
 * manifest files and import/annotation patterns of the pilot stack, plus a file category. Never skill ids or weights.
 * Plain regex on the diff text; shortcut: no AST, upgrade when a detector needs real parsing.
 */
final class Detectors {
  enum Category { SOURCE, TEST, SECURITY_CONFIG, DESIGN_DOC, DOC, BUILD, CONFIG, OTHER }

  /** Categories whose content needs semantic (AI) reading. */
  static final Set<Category> SEMANTIC = EnumSet.of(Category.SOURCE, Category.TEST, Category.SECURITY_CONFIG,
      Category.DESIGN_DOC);

  private record Rule(String fact, Pattern path, Pattern content) {}

  private static final String JAVA = "\\.java$";
  private static final String TS = "\\.ts$";
  private static final List<Rule> RULES = List.of(
      rule("language:java", JAVA, ""),
      rule("language:typescript", TS, ""),
      rule("language:html", "\\.html$", ""),
      rule("language:sql", "\\.sql$", ""),
      rule("build:maven", "(^|/)pom\\.xml$", ""),
      rule("build:gradle", "(^|/)(build|settings)\\.gradle(\\.kts)?$", ""),
      rule("build:npm", "(^|/)package\\.json$", ""),
      rule("framework:angular", "(^|/)angular\\.json$", ""),
      rule("framework:angular", TS, "['\"]@angular/"),
      rule("framework:angular", "(^|/)package\\.json$", "\"@angular/"),
      rule("framework:spring", JAVA, "org\\.springframework|@(RestController|Controller|Service|Repository|Component"
          + "|Configuration|Autowired|Transactional|Bean)\\b"),
      rule("framework:spring-boot", JAVA, "org\\.springframework\\.boot|@SpringBootApplication|@SpringBootTest"),
      rule("framework:spring-boot", "(^|/)(pom\\.xml|build\\.gradle(\\.kts)?)$", "spring-boot"),
      rule("persistence:jpa", JAVA, "(jakarta|javax)\\.persistence|@Entity\\b"),
      rule("migration:flyway", "(^|/)db/migration/(V\\d+(_\\d+)*|R)__[^/]+\\.sql$", ""),
      rule("database:oracle", "\\.sql$", "(?i)\\b(VARCHAR2|NVL2?|ROWNUM|SYSDATE|SYSTIMESTAMP|CONNECT\\s+BY"
          + "|PLS_INTEGER|BULK\\s+COLLECT)\\b|\\bNUMBER\\s*\\("),
      rule("test:junit", JAVA, "org\\.junit"),
      rule("test:mockito", JAVA, "org\\.mockito"),
      rule("test:vitest", TS, "from\\s+['\"]vitest['\"]"),
      rule("library:rxjs", TS, "from\\s+['\"]rxjs"));

  private static final Pattern TEST = Pattern.compile(
      "(^|/)(src/test|tests?|__tests__|e2e)/|(Test|Tests|IT)\\.(java|kt|groovy)$|\\.(spec|test)\\.[jt]sx?$");
  private static final Pattern SECURITY_NAME = Pattern.compile(
      "security|auth|cors|csp|jwt|oauth|saml|keycloak|ldap|ssl|tls|keystore|truststore|rbac|permission|polic(y|ies)");
  private static final Pattern SECURITY_CONTENT = Pattern.compile("(?i)security|oauth|jwt|cors|csp|ssl|tls|keystore"
      + "|truststore|password|secret|issuer-uri|permit-?all|authoriz|authentic");
  private static final Pattern DESIGN = Pattern.compile(
      "(?i)\\b(adr|architecture|design|decision|rfc|trade-?offs?|sequence diagram|threat model)\\b");
  private static final Set<String> BUILD = Set.of("pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle",
      "settings.gradle.kts", "gradle.properties", "package.json", "angular.json", ".gitlab-ci.yml", "dockerfile");
  private static final Set<String> DOC = Set.of("md", "adoc", "rst", "txt");
  private static final Set<String> SOURCE = Set.of("java", "kt", "groovy", "ts", "tsx", "js", "jsx", "html", "scss",
      "css", "sql", "pls", "pks", "pkb", "py", "sh", "go", "cs");
  private static final Set<String> CONFIG = Set.of("yml", "yaml", "properties", "xml", "json", "conf", "toml", "ini");

  private Detectors() {}

  private static Rule rule(String fact, String path, String content) {
    return new Rule(fact, Pattern.compile(path), Pattern.compile(content));
  }

  static SortedSet<String> technologies(FileChange f) {
    SortedSet<String> facts = new TreeSet<>();
    for (Rule r : RULES) {
      if (r.path().matcher(f.path()).find() && r.content().matcher(f.diff()).find()) {
        facts.add(r.fact());
      }
    }
    return facts;
  }

  /** Test first, then security (by name, or config whose changed lines touch security), build, docs, source, config. */
  static Category category(FileChange f) {
    String name = f.path().substring(f.path().lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
    String ext = name.substring(name.lastIndexOf('.') + 1);
    String changed = String.join("\n", f.minus()) + "\n" + String.join("\n", f.plus());
    if (TEST.matcher(f.path()).find()) {
      return Category.TEST;
    }
    if (SECURITY_NAME.matcher(name).find() || CONFIG.contains(ext) && SECURITY_CONTENT.matcher(changed).find()) {
      return Category.SECURITY_CONFIG;
    }
    if (BUILD.contains(name)) {
      return Category.BUILD;
    }
    if (DOC.contains(ext)) {
      return DESIGN.matcher(f.path() + "\n" + changed).find() ? Category.DESIGN_DOC : Category.DOC;
    }
    if (SOURCE.contains(ext)) {
      return Category.SOURCE;
    }
    return CONFIG.contains(ext) ? Category.CONFIG : Category.OTHER;
  }
}
