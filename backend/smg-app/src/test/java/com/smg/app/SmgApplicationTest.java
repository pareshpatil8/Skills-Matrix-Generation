package com.smg.app;

import org.junit.jupiter.api.Test;

class SmgApplicationTest {
  @Test
  void mainStarts() {
    // Context stays up until the JVM's shutdown hook; own DB so it never touches the shared test one.
    SmgApplication.main(new String[] {"--spring.profiles.active=test", "--server.port=0",
        "--spring.datasource.url=jdbc:h2:mem:main-test;MODE=Oracle;DB_CLOSE_DELAY=-1", "--spring.main.banner-mode=off"});
  }
}
