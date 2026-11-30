package com.smg.ai;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * Throwaway self-signed PKI made with keytool: server (SAN localhost/127.0.0.1), wrong-name (SAN wrong.example),
 * client. trust.p12 (Qwen client side) trusts server and wrong-name; server-trust.p12 trusts the client.
 */
final class Tls {
  static final String PASS = "changeit";
  private static Path dir;

  static synchronized Path dir() throws IOException, InterruptedException {
    if (dir == null) {
      Path d = Files.createTempDirectory("smg-tls");
      gen(d, "server", "dns:localhost,ip:127.0.0.1");
      gen(d, "wrong", "dns:wrong.example");
      gen(d, "client", "dns:client.example");
      trust(d, "trust.p12", "server", "wrong");
      trust(d, "server-trust.p12", "client");
      dir = d;
    }
    return dir;
  }

  static Path file(String name) throws IOException, InterruptedException {
    return dir().resolve(name);
  }

  /** Server-side context: key {@code alias}.p12, trusting server-trust.p12 (for mTLS). */
  static SSLContext server(String alias) throws Exception {
    KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    kmf.init(load(file(alias + ".p12")), PASS.toCharArray());
    TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    tmf.init(load(file("server-trust.p12")));
    SSLContext ctx = SSLContext.getInstance("TLS");
    ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
    return ctx;
  }

  private static KeyStore load(Path p) throws Exception {
    KeyStore ks = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(p)) {
      ks.load(in, PASS.toCharArray());
    }
    return ks;
  }

  private static void gen(Path d, String alias, String san) throws IOException, InterruptedException {
    keytool(d, "-genkeypair", "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=" + alias,
        "-ext", "SAN=" + san, "-validity", "2", "-storetype", "PKCS12", "-keystore", alias + ".p12",
        "-storepass", PASS, "-keypass", PASS);
    keytool(d, "-exportcert", "-alias", alias, "-keystore", alias + ".p12", "-storepass", PASS, "-file", alias + ".cer");
  }

  private static void trust(Path d, String store, String... aliases) throws IOException, InterruptedException {
    for (String a : aliases) {
      keytool(d, "-importcert", "-noprompt", "-alias", a, "-file", a + ".cer", "-keystore", store, "-storepass", PASS,
          "-storetype", "PKCS12");
    }
  }

  private static void keytool(Path d, String... args) throws IOException, InterruptedException {
    List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "keytool").toString()));
    cmd.addAll(List.of(args));
    Process p = new ProcessBuilder(cmd).directory(d.toFile()).redirectErrorStream(true).start();
    String out = new String(p.getInputStream().readAllBytes());
    if (p.waitFor() != 0) {
      throw new IllegalStateException("keytool failed: " + out);
    }
  }

  private Tls() {
  }
}
