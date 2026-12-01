package com.smg.source;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * AES-256-GCM for credential secrets (threat row 8). Stored blob = nonce(12) || ciphertext || tag(16); the key id column
 * says which master key sealed it. Master key: SMG_SECRET_KEY (base64, 32 bytes) or SMG_SECRET_KEY_FILE; it is never stored or
 * logged. Only the dev and test profiles may start without one (ephemeral key, secrets die with the process).
 * The GCM additional data is "credential_alias:&lt;id&gt;", so a blob copied to another alias row fails to open (R1 Sev4 #2).
 * Blobs sealed before that change (no AAD) no longer open; none exist in production, so there is no data migration.
 */
@Component
public class SecretCipher {
  private static final Logger LOG = LoggerFactory.getLogger(SecretCipher.class);
  private static final int NONCE_BYTES = 12;
  private static final SecureRandom RANDOM = new SecureRandom();

  private final SecretKeySpec key;
  private final String keyId;

  SecretCipher(Environment env) {
    this.key = new SecretKeySpec(masterKey(env), "AES");
    this.keyId = env.getProperty("SMG_SECRET_KEY_ID", "k1");
  }

  private static byte[] masterKey(Environment env) {
    String inline = env.getProperty("SMG_SECRET_KEY", "");
    String file = env.getProperty("SMG_SECRET_KEY_FILE", "");
    byte[] raw;
    if (!inline.isBlank()) {
      raw = decode(inline);
    } else if (!file.isBlank()) {
      try {
        raw = decode(Files.readString(Path.of(file)));
      } catch (IOException e) {
        throw new IllegalStateException("SMG_SECRET_KEY_FILE cannot be read", e);
      }
    } else if (env.acceptsProfiles(Profiles.of("dev", "test"))) {
      LOG.warn("No SMG_SECRET_KEY: using an ephemeral key, stored credential secrets are unreadable after restart");
      raw = new byte[32];
      RANDOM.nextBytes(raw);
    } else {
      throw new IllegalStateException("SMG_SECRET_KEY or SMG_SECRET_KEY_FILE is required");
    }
    if (raw.length != 32) {
      throw new IllegalStateException("The secret master key must be exactly 32 bytes (base64)");
    }
    return raw;
  }

  private static byte[] decode(String base64) {
    try {
      return Base64.getDecoder().decode(base64.trim());
    } catch (IllegalArgumentException e) { // the JDK message quotes the offending character: do not propagate it
      throw new IllegalStateException("The secret master key is not valid base64");
    }
  }

  public String keyId() {
    return keyId;
  }

  byte[] seal(String secret, long aliasId) {
    return seal(secret, "credential_alias:" + aliasId);
  }

  /** {@code aad} binds the blob to its row and table: a blob copied elsewhere fails to open. */
  public byte[] seal(String secret, String aad) {
    byte[] nonce = new byte[NONCE_BYTES];
    RANDOM.nextBytes(nonce);
    byte[] ct = run(Cipher.ENCRYPT_MODE, nonce, aad, secret.getBytes(StandardCharsets.UTF_8));
    return ByteBuffer.allocate(NONCE_BYTES + ct.length).put(nonce).put(ct).array();
  }

  /** A blob sealed under another key id is refused: master-key rotation is a re-seal runbook step (T29). */
  String open(byte[] blob, String storedKeyId, long aliasId) {
    return open(blob, storedKeyId, "credential_alias:" + aliasId);
  }

  public String open(byte[] blob, String storedKeyId, String aad) {
    if (!keyId.equals(storedKeyId)) {
      throw new IllegalStateException("Secret was sealed with key '" + storedKeyId + "', active key is '" + keyId + "'");
    }
    byte[] nonce = Arrays.copyOfRange(blob, 0, NONCE_BYTES);
    return new String(run(Cipher.DECRYPT_MODE, nonce, aad, Arrays.copyOfRange(blob, NONCE_BYTES, blob.length)),
        StandardCharsets.UTF_8);
  }

  private byte[] run(int mode, byte[] nonce, String aad, byte[] input) {
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(mode, key, new GCMParameterSpec(128, nonce));
      cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
      return cipher.doFinal(input);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Secret could not be processed (wrong key or corrupted data)");
    }
  }
}
