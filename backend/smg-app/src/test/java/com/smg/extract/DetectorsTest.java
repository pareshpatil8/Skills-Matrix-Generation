package com.smg.extract;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Technology facts and categories, positive and negative per rule. */
class DetectorsTest {

  @ParameterizedTest
  @CsvSource(delimiter = '|', textBlock = """
      A.java                    | +class A {}                                              | language:java
      A.java                    | +import org.springframework.stereotype.Service;           | framework:spring,language:java
      A.java                    | +@Transactional                                          | framework:spring,language:java
      A.java                    | +@TransactionalX                                         | language:java
      A.java                    | +import org.springframework.boot.SpringApplication;       | framework:spring,framework:spring-boot,language:java
      A.java                    | +@SpringBootTest\\n+import org.junit.jupiter.api.Test;\\n+import org.mockito.Mockito; | framework:spring-boot,language:java,test:junit,test:mockito
      A.java                    | +@Entity                                                 | language:java,persistence:jpa
      A.java                    | +import jakarta.persistence.Id;                           | language:java,persistence:jpa
      A.java                    | +@EntityListeners                                        | language:java
      a.component.ts            | +import { Component } from '@angular/core';\\n+import { of } from 'rxjs'; | framework:angular,language:typescript,library:rxjs
      a.spec.ts                 | +import { it } from 'vitest';                            | language:typescript,test:vitest
      a.ts                      | +const x = 'rxjs';                                       | language:typescript
      a.html                    | +<p></p>                                                 | language:html
      pom.xml                   | +<artifactId>spring-boot-starter</artifactId>            | build:maven,framework:spring-boot
      pom.xml                   | +<x/>                                                    | build:maven
      mypom.xml                 | +<x/>                                                    | ''
      build.gradle.kts          | +x                                                       | build:gradle
      settings.gradle           | +x                                                       | build:gradle
      web/package.json          | +"@angular/core": "22"                                   | build:npm,framework:angular
      angular.json              | +{}                                                      | framework:angular
      db/migration/V14__x.sql   | +CREATE TABLE t (a VARCHAR2(10));                        | database:oracle,language:sql,migration:flyway
      db/migration/V1_2__x.sql  | +select 1                                                | language:sql,migration:flyway
      db/migration/R__views.sql | +select 1                                                | language:sql,migration:flyway
      sql/V1__a.sql             | +select 1                                                | language:sql
      q.sql                     | +select nvl(a, 0) from t                                 | database:oracle,language:sql
      q.sql                     | +select a from t connect  by x                           | database:oracle,language:sql
      q.sql                     | +a NUMBER (5)                                            | database:oracle,language:sql
      q.sql                     | +select a from t                                         | language:sql
      README.md                 | +text                                                    | ''
      """)
  void technologies(String path, String diff, String expected) {
    assertThat(String.join(",", Detectors.technologies(FiltersTest.f(path, diff.replace("\\n", "\n"), false))))
        .isEqualTo(expected);
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', textBlock = """
      src/test/java/FooTest.java          | +x                               | TEST
      web/foo.spec.ts                     | +x                               | TEST
      x/FooIT.java                        | +x                               | TEST
      e2e/a.ts                            | +x                               | TEST
      src/latest.ts                       | +x                               | SOURCE
      config/SecurityConfig.java          | +x                               | SECURITY_CONFIG
      app/application.yml                 | +spring.security.oauth2.x: y     | SECURITY_CONFIG
      app/application.properties          | -jwt.key=x                       | SECURITY_CONFIG
      app/application.yml                 | +server.port: 8080               | CONFIG
      src/Foo.java                        | +String password;                | SOURCE
      pom.xml                             | +<x/>                            | BUILD
      pom.xml                             | +spring-boot-starter-security    | SECURITY_CONFIG
      Dockerfile                          | +FROM x                          | BUILD
      docs/adr/0001-use-h2.md             | +text                            | DESIGN_DOC
      notes.md                            | +## Design rationale             | DESIGN_DOC
      README.md                           | +Fix typo                        | DOC
      db/q.sql                            | +select 1                        | SOURCE
      logo.svg                            | +<svg/>                          | OTHER
      """)
  void categories(String path, String diff, Detectors.Category expected) {
    assertThat(Detectors.category(FiltersTest.f(path, "@@ -1 +1 @@\n" + diff, false))).isEqualTo(expected);
  }

  @Test
  void theUtilityClassConstructorIsInaccessibleButExecutable() throws Exception {
    var c = Detectors.class.getDeclaredConstructor();
    c.setAccessible(true);
    assertThat(c.newInstance()).isNotNull();
  }
}
