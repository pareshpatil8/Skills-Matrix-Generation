package com.smg.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

class SecretCipherTest {
  static String key(int bytes) {
    byte[] raw = new byte[bytes];
    java.util.Arrays.fill(raw, (byte) 7);
    return Base64.getEncoder().encodeToString(raw);
  }

  static MockEnvironment env(String profile) {
    MockEnvironment env = new MockEnvironment();
    env.setActiveProfiles(profile);
    return env;
  }

  @Test
  void roundTripWithLayoutNonceAndDefaultKeyId() {
    SecretCipher c = new SecretCipher(env("prod").withProperty("SMG_SECRET_KEY", key(32)));
    byte[] a = c.seal("glpat-secret", 1);
    byte[] b = c.seal("glpat-secret", 1);
    assertThat(c.keyId()).isEqualTo("k1");
    assertThat(a).hasSize(12 + "glpat-secret".length() + 16).isNotEqualTo(b);
    assertThat(new String(a, StandardCharsets.ISO_8859_1)).doesNotContain("glpat");
    assertThat(c.open(a, "k1", 1)).isEqualTo("glpat-secret");
    assertThat(c.open(b, "k1", 1)).isEqualTo("glpat-secret");
  }

  @Test
  void keyIdIsConfigurableAndMustMatchOnOpen() {
    SecretCipher c = new SecretCipher(env("prod").withProperty("SMG_SECRET_KEY", key(32)).withProperty("SMG_SECRET_KEY_ID", "k2"));
    byte[] blob = c.seal("x", 1);
    assertThat(c.keyId()).isEqualTo("k2");
    assertThatThrownBy(() -> c.open(blob, "k1", 1)).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("'k1'").hasMessageContaining("'k2'");
  }

  @Test
  void tamperedOrForeignCiphertextIsRejectedWithoutDetails() {
    SecretCipher c = new SecretCipher(env("prod").withProperty("SMG_SECRET_KEY", key(32)));
    byte[] blob = c.seal("x", 1);
    blob[blob.length - 1] ^= 1;
    assertThatThrownBy(() -> c.open(blob, "k1", 1)).isInstanceOf(IllegalStateException.class)
        .hasMessage("Secret could not be processed (wrong key or corrupted data)").hasNoCause();
    SecretCipher other = new SecretCipher(env("dev"));
    assertThatThrownBy(() -> other.open(c.seal("x", 1), "k1", 1)).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void ciphertextIsBoundToItsAliasId() {
    SecretCipher c = new SecretCipher(env("prod").withProperty("SMG_SECRET_KEY", key(32)));
    byte[] blob = c.seal("s", 7);
    assertThat(c.open(blob, "k1", 7)).isEqualTo("s");
    assertThatThrownBy(() -> c.open(blob, "k1", 8)).isInstanceOf(IllegalStateException.class)
        .hasMessage("Secret could not be processed (wrong key or corrupted data)");
  }

  @Test
  void keyFileIsUsedWhenNoInlineKey(@TempDir Path dir) throws Exception {
    Path file = Files.writeString(dir.resolve("key"), key(32) + "\n");
    SecretCipher c = new SecretCipher(env("prod").withProperty("SMG_SECRET_KEY_FILE", file.toString()));
    SecretCipher inline = new SecretCipher(env("prod").withProperty("SMG_SECRET_KEY", key(32)));
    assertThat(inline.open(c.seal("s", 1), "k1", 1)).isEqualTo("s");
  }

  @Test
  void inlineKeyWinsOverFile(@TempDir Path dir) throws Exception {
    Path file = Files.writeString(dir.resolve("key"), "not-used");
    assertThat(new SecretCipher(env("prod").withProperty("SMG_SECRET_KEY", key(32))
        .withProperty("SMG_SECRET_KEY_FILE", file.toString())).keyId()).isEqualTo("k1");
  }

  @Test
  void unreadableKeyFileFails(@TempDir Path dir) {
    MockEnvironment e = env("prod").withProperty("SMG_SECRET_KEY_FILE", dir.resolve("missing").toString());
    assertThatThrownBy(() -> new SecretCipher(e)).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("cannot be read");
  }

  @Test
  void missingKeyFailsStartupOutsideDevAndTest() {
    assertThatThrownBy(() -> new SecretCipher(env("prod"))).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("SMG_SECRET_KEY");
    assertThatThrownBy(() -> new SecretCipher(new MockEnvironment())).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new SecretCipher(env("prod").withProperty("SMG_SECRET_KEY", "  ")))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void devAndTestGetAnEphemeralKeyDifferentPerInstance() {
    for (String profile : new String[] {"dev", "test"}) {
      SecretCipher a = new SecretCipher(env(profile));
      SecretCipher b = new SecretCipher(env(profile));
      assertThat(a.open(a.seal("s", 1), "k1", 1)).isEqualTo("s");
      byte[] blob = a.seal("s", 1);
      assertThatThrownBy(() -> b.open(blob, "k1", 1)).isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void invalidKeyIsRejectedWithoutQuotingIt() {
    MockEnvironment bad = env("prod").withProperty("SMG_SECRET_KEY", "!!!SUPERSECRET-not-base64!!!");
    assertThatThrownBy(() -> new SecretCipher(bad)).isInstanceOf(IllegalStateException.class)
        .hasMessage("The secret master key is not valid base64").hasNoCause();
    for (int bytes : new int[] {16, 31, 33}) {
      MockEnvironment e = env("prod").withProperty("SMG_SECRET_KEY", key(bytes));
      assertThatThrownBy(() -> new SecretCipher(e)).isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("32 bytes");
    }
  }
}
