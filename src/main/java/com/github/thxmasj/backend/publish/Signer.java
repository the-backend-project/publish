package com.github.thxmasj.backend.publish;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPPrivateKey;
import org.bouncycastle.openpgp.PGPSecretKey;
import org.bouncycastle.openpgp.PGPSecretKeyRing;
import org.bouncycastle.openpgp.PGPSecretKeyRingCollection;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureGenerator;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.operator.bc.BcKeyFingerprintCalculator;
import org.bouncycastle.openpgp.operator.bc.BcPBESecretKeyDecryptorBuilder;
import org.bouncycastle.openpgp.operator.bc.BcPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.bc.BcPGPDigestCalculatorProvider;

/**
 * Signs files with an OpenPGP key, as Maven Central requires of every file it publishes: a detached signature in ASCII
 * armor, the {@code .asc} file next to it, as {@code gpg --armor --detach-sign} makes it.
 */
final class Signer {

  private final PGPSecretKey key;
  private final PGPPrivateKey privateKey;

  private Signer(PGPSecretKey key, PGPPrivateKey privateKey) {
    this.key = key;
    this.privateKey = privateKey;
  }

  /**
   * The signer with the first signing key of the secret key, as {@code gpg --armor --export-secret-keys} exports it.
   *
   * @param armoredSecretKey the secret key in ASCII armor
   * @param passphrase       the passphrase of the key, or empty for a key without one
   */
  static Signer of(String armoredSecretKey, String passphrase) {
    try (InputStream in = PGPUtil.getDecoderStream(
        new ByteArrayInputStream(armoredSecretKey.getBytes(StandardCharsets.US_ASCII)))) {
      PGPSecretKeyRingCollection rings = new PGPSecretKeyRingCollection(in, new BcKeyFingerprintCalculator());
      for (Iterator<PGPSecretKeyRing> ringIterator = rings.getKeyRings(); ringIterator.hasNext(); ) {
        for (Iterator<PGPSecretKey> keys = ringIterator.next().getSecretKeys(); keys.hasNext(); ) {
          PGPSecretKey key = keys.next();
          if (key.isSigningKey() && !key.isPrivateKeyEmpty()) {
            PGPPrivateKey privateKey = key.extractPrivateKey(
                new BcPBESecretKeyDecryptorBuilder(new BcPGPDigestCalculatorProvider()).build(passphrase.toCharArray()));
            return new Signer(key, privateKey);
          }
        }
      }
      throw new IllegalArgumentException("The secret key has no key that signs");
    } catch (PGPException e) {
      throw new IllegalArgumentException("Can't read the secret key, or its passphrase is wrong: " + e.getMessage(), e);
    } catch (IOException e) {
      throw new IllegalArgumentException("Can't read the secret key: " + e.getMessage(), e);
    }
  }

  /** The id of the key that signs, in hex, as {@code gpg --list-keys --keyid-format long} shows it. */
  String keyId() {
    return String.format("%016X", key.getKeyID());
  }

  /** The detached signature of the content, in ASCII armor. */
  byte[] sign(byte[] content) {
    try {
      PGPSignatureGenerator generator = new PGPSignatureGenerator(
          new BcPGPContentSignerBuilder(key.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256),
          key.getPublicKey());
      generator.init(PGPSignature.BINARY_DOCUMENT, privateKey);
      generator.update(content);
      ByteArrayOutputStream armored = new ByteArrayOutputStream();
      try (ArmoredOutputStream out = ArmoredOutputStream.builder().clearHeaders().build(armored)) {
        generator.generate().encode(out);
      }
      return armored.toByteArray();
    } catch (PGPException e) {
      throw new IllegalStateException("Signing failed: " + e.getMessage(), e);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  byte[] sign(Path file) {
    try {
      return sign(Files.readAllBytes(file));
    } catch (IOException e) {
      throw new UncheckedIOException("Reading " + file, e);
    }
  }
}
