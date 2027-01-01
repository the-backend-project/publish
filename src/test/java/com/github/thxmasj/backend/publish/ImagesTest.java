package com.github.thxmasj.backend.publish;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ImagesTest {

  private static final Map<String, String> LABELS = Map.of(
      "org.opencontainers.image.source", "https://github.com/the-backend-project/kibitzer",
      "org.opencontainers.image.version", "0.3.0"
  );

  @TempDir
  Path directory;

  private FakeRegistry registry;
  private FakeRegistry otherRegistry;
  private final ByteArrayOutputStream log = new ByteArrayOutputStream();

  @BeforeEach
  void startRegistries() {
    registry = new FakeRegistry();
    otherRegistry = new FakeRegistry();
  }

  @AfterEach
  void stopRegistries() {
    registry.close();
    otherRegistry.close();
  }

  private Images images(String dockerConfig, int attempts) {
    PrintStream out = new PrintStream(log, true, StandardCharsets.UTF_8);
    return new Images(new RegistryClient(RegistryCredentials.parse(dockerConfig), new Retry(attempts, Duration.ZERO, out)), out);
  }

  private String loginsWithPassword() {
    String auth = java.util.Base64.getEncoder().encodeToString(
        (FakeRegistry.USER + ":" + FakeRegistry.PASSWORD).getBytes(StandardCharsets.UTF_8));
    return "{\"auths\":{\"" + registry.host() + "\":{\"auth\":\"" + auth + "\"},"
        + "\"" + otherRegistry.host() + "\":{\"auth\":\"" + auth + "\"}}}";
  }

  @Test
  void pushesAnImageByItsDigestAndTag() throws IOException {
    Path layout = TestLayouts.write(directory.resolve("image"), LABELS, false);
    ImageReference target = ImageReference.parse(registry.host() + "/the-backend-project/kibitzer-api:0.3.0");

    String digest = images(loginsWithPassword(), 1).push(OciLayout.open(layout), target);

    assertEquals(TestLayouts.digest(layout), digest);
    Map<String, byte[]> manifests = registry.manifests.get("the-backend-project/kibitzer-api");
    assertArrayEquals(manifests.get(digest), manifests.get("0.3.0"));
    assertEquals(RegistryClient.OCI_MANIFEST, registry.manifestTypes.get(digest));
    assertEquals(2, registry.blobs.get("the-backend-project/kibitzer-api").size());
    assertTrue(log.toString().contains("Pushed " + target + " as " + target.pinned(digest)));
  }

  @Test
  void pushesAnIndexWithAnAttestation() throws IOException {
    Path layout = TestLayouts.write(directory.resolve("image"), LABELS, true);
    ImageReference target = ImageReference.parse(registry.host() + "/o/api:1.0.0");
    Images images = images(loginsWithPassword(), 1);
    images.checkLabels(OciLayout.open(layout), LABELS);

    String digest = images.push(OciLayout.open(layout), target);

    assertEquals(TestLayouts.digest(layout), digest);
    assertEquals(RegistryClient.OCI_INDEX, registry.manifestTypes.get(digest));
    // The index, tagged and by digest, and its two manifests by digest
    assertEquals(3, registry.manifests.get("o/api").values().stream().distinct().count());
    assertEquals(4, registry.blobs.get("o/api").size());
  }

  @Test
  void uploadsNoBlobTheRegistryHas() throws IOException {
    Path layout = TestLayouts.write(directory.resolve("image"), LABELS, false);
    Images images = images(loginsWithPassword(), 1);
    images.push(OciLayout.open(layout), ImageReference.parse(registry.host() + "/o/api:1.0.0"));
    int uploads = registry.uploadsDone.get();

    images.push(OciLayout.open(layout), ImageReference.parse(registry.host() + "/o/api:latest"));

    assertEquals(2, uploads);
    assertEquals(uploads, registry.uploadsDone.get());
  }

  @Test
  void triesAgainWhenTheRegistryDeniesTheManifestOfANewPackage() throws IOException {
    Path layout = TestLayouts.write(directory.resolve("image"), LABELS, false);
    registry.manifestDenials.set(2);

    String digest = images(loginsWithPassword(), 4).push(OciLayout.open(layout),
        ImageReference.parse(registry.host() + "/o/api:1.0.0"));

    assertEquals(TestLayouts.digest(layout), digest);
    assertTrue(log.toString().contains("failed (Pushing the manifest of " + registry.host() + "/o/api:1.0.0 answered 403"));
  }

  @Test
  void givesUpAfterTheAttempts() throws IOException {
    Path layout = TestLayouts.write(directory.resolve("image"), LABELS, false);
    registry.manifestDenials.set(3);

    RegistryClient.RegistryException e = assertThrows(RegistryClient.RegistryException.class,
        () -> images(loginsWithPassword(), 3).push(OciLayout.open(layout), ImageReference.parse(registry.host() + "/o/api:1.0.0")));

    assertEquals(403, e.status());
  }

  @Test
  void failsWithoutALogin() throws IOException {
    Path layout = TestLayouts.write(directory.resolve("image"), LABELS, false);

    RegistryClient.RegistryException e = assertThrows(RegistryClient.RegistryException.class,
        () -> images("{}", 1).push(OciLayout.open(layout), ImageReference.parse(registry.host() + "/o/api:1.0.0")));

    assertTrue(e.getMessage().contains("with no login for it: log in with docker login"), e.getMessage());
  }

  @Test
  void logsInWithAnIdentityToken() throws IOException {
    Path layout = TestLayouts.write(directory.resolve("image"), LABELS, false);
    String config = "{\"auths\":{\"" + registry.host() + "\":{\"auth\":\""
        + java.util.Base64.getEncoder().encodeToString("00000000-0000-0000-0000-000000000000:".getBytes(StandardCharsets.UTF_8))
        + "\",\"identitytoken\":\"" + FakeRegistry.REFRESH_TOKEN + "\"}}}";

    String digest = images(config, 1).push(OciLayout.open(layout), ImageReference.parse(registry.host() + "/o/api:1.0.0"));

    assertEquals(TestLayouts.digest(layout), digest);
  }

  @Test
  void refusesAnImageWithoutTheLabels() throws IOException {
    Path layout = TestLayouts.write(directory.resolve("image"),
        Map.of("org.opencontainers.image.source", "https://github.com/the-backend-project/kibitzer"), true);

    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> images("{}", 1).checkLabels(OciLayout.open(layout), LABELS));

    assertTrue(e.getMessage().contains("org.opencontainers.image.version=0.3.0 (it has none)"), e.getMessage());
  }

  @Test
  void copiesAnImageToAnotherRegistryByDigest() throws IOException {
    Path layout = TestLayouts.write(directory.resolve("image"), LABELS, true);
    Images images = images(loginsWithPassword(), 1);
    String digest = images.push(OciLayout.open(layout), ImageReference.parse(registry.host() + "/o/api:1.0.0"));

    String copied = images.copy(
        ImageReference.parse(registry.host() + "/o/api@" + digest),
        ImageReference.parse(otherRegistry.host() + "/mirror/api:1.0.0")
    );

    assertEquals(digest, copied);
    assertArrayEquals(registry.manifests.get("o/api").get(digest), otherRegistry.manifests.get("mirror/api").get("1.0.0"));
    assertEquals(registry.blobs.get("o/api").keySet(), otherRegistry.blobs.get("mirror/api").keySet());
    // Read through the storage a redirect points to
    assertTrue(registry.requests.stream().anyMatch(r -> r.startsWith("GET /storage/o/api/blobs/")));
  }

  @Test
  void mountsTheBlobsOfACopyInTheSameRegistry() throws IOException {
    Path layout = TestLayouts.write(directory.resolve("image"), LABELS, false);
    Images images = images(loginsWithPassword(), 1);
    images.push(OciLayout.open(layout), ImageReference.parse(registry.host() + "/o/api:1.0.0"));
    int uploads = registry.uploadsDone.get();

    images.copy(ImageReference.parse(registry.host() + "/o/api:1.0.0"), ImageReference.parse(registry.host() + "/o/copy:1.0.0"));

    assertEquals(2, registry.mounts.get());
    assertEquals(uploads, registry.uploadsDone.get());
  }

  @Test
  void findsTheDigestOfATag() throws IOException {
    Path layout = TestLayouts.write(directory.resolve("image"), LABELS, false);
    Images images = images(loginsWithPassword(), 1);
    String digest = images.push(OciLayout.open(layout), ImageReference.parse(registry.host() + "/o/api:1.0.0"));

    assertEquals(digest, images.digest(ImageReference.parse(registry.host() + "/o/api:1.0.0")));
  }

  @Test
  void refusesAManifestThatIsNotTheDigestAskedFor() throws IOException {
    Path layout = TestLayouts.write(directory.resolve("image"), LABELS, false);
    Images images = images(loginsWithPassword(), 1);
    images.push(OciLayout.open(layout), ImageReference.parse(registry.host() + "/o/api:1.0.0"));
    String otherDigest = "sha256:" + "0".repeat(64);
    registry.manifests.get("o/api").put(otherDigest, registry.manifests.get("o/api").get("1.0.0"));

    assertThrows(IllegalStateException.class,
        () -> images.digest(ImageReference.parse(registry.host() + "/o/api@" + otherDigest)));
  }
}
