package com.github.thxmasj.backend.publish;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** The digests of content, as registries and Maven repositories name and check it. */
final class Digests {

  private Digests() {
  }

  /** The digest of the bytes as a registry names it, {@code sha256:<hex>}. */
  static String sha256(byte[] bytes) {
    return "sha256:" + hex("SHA-256", bytes);
  }

  /** The digest of the file as a registry names it, {@code sha256:<hex>}. */
  static String sha256(Path file) throws IOException {
    return "sha256:" + hex("SHA-256", file);
  }

  /** The hexadecimal digest of the bytes with the algorithm, such as {@code SHA-1}, as a Maven repository has it. */
  static String hex(String algorithm, byte[] bytes) {
    return HexFormat.of().formatHex(messageDigest(algorithm).digest(bytes));
  }

  static String hex(String algorithm, Path file) throws IOException {
    MessageDigest digest = messageDigest(algorithm);
    try (InputStream in = Files.newInputStream(file)) {
      byte[] buffer = new byte[1 << 16];
      for (int read; (read = in.read(buffer)) > 0; ) {
        digest.update(buffer, 0, read);
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static MessageDigest messageDigest(String algorithm) {
    try {
      return MessageDigest.getInstance(algorithm);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(algorithm + " is missing from the JDK", e);
    }
  }
}
