package com.github.thxmasj.backend.publish;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Collectors;

/** OCI image layouts for the tests, as docker buildx writes them. */
final class TestLayouts {

  private TestLayouts() {
  }

  /**
   * Writes an image of one layer with the labels, as a manifest, or, with an attestation, as an index of the image's
   * manifest and an attestation manifest, as buildx writes an image with provenance.
   */
  static Path write(Path directory, Map<String, String> labels, boolean withAttestation) throws IOException {
    Files.createDirectories(directory.resolve("blobs/sha256"));
    String labelsJson = labels.entrySet().stream()
        .map(e -> Json.quote(e.getKey()) + ":" + Json.quote(e.getValue()))
        .collect(Collectors.joining(",", "{", "}"));
    byte[] layer = ("layer of " + directory).getBytes(StandardCharsets.UTF_8);
    byte[] config = ("{\"architecture\":\"amd64\",\"os\":\"linux\",\"config\":{\"Labels\":" + labelsJson + "}}")
        .getBytes(StandardCharsets.UTF_8);
    byte[] manifest = manifest(config, layer, "application/vnd.oci.image.layer.v1.tar+gzip");
    blob(directory, layer);
    blob(directory, config);
    blob(directory, manifest);
    String image = descriptor(RegistryClient.OCI_MANIFEST, manifest, "");
    if (withAttestation) {
      byte[] statement = "{\"_type\":\"https://in-toto.io/Statement/v0.1\"}".getBytes(StandardCharsets.UTF_8);
      byte[] emptyConfig = "{}".getBytes(StandardCharsets.UTF_8);
      byte[] attestation = manifest(emptyConfig, statement, "application/vnd.in-toto+json");
      blob(directory, statement);
      blob(directory, emptyConfig);
      blob(directory, attestation);
      byte[] index = ("{\"schemaVersion\":2,\"mediaType\":\"" + RegistryClient.OCI_INDEX + "\",\"manifests\":["
          + image + ","
          + descriptor(RegistryClient.OCI_MANIFEST, attestation,
              ",\"annotations\":{\"vnd.docker.reference.type\":\"attestation-manifest\",\"vnd.docker.reference.digest\":\""
                  + Digests.sha256(manifest) + "\"}")
          + "]}").getBytes(StandardCharsets.UTF_8);
      blob(directory, index);
      image = descriptor(RegistryClient.OCI_INDEX, index, "");
    }
    Files.writeString(directory.resolve("index.json"), "{\"schemaVersion\":2,\"manifests\":[" + image + "]}");
    Files.writeString(directory.resolve("oci-layout"), "{\"imageLayoutVersion\":\"1.0.0\"}");
    return directory;
  }

  private static byte[] manifest(byte[] config, byte[] layer, String layerType) {
    return ("{\"schemaVersion\":2,\"mediaType\":\"" + RegistryClient.OCI_MANIFEST + "\","
        + "\"config\":" + descriptor("application/vnd.oci.image.config.v1+json", config, "") + ","
        + "\"layers\":[" + descriptor(layerType, layer, "") + "]}").getBytes(StandardCharsets.UTF_8);
  }

  private static String descriptor(String mediaType, byte[] content, String more) {
    return "{\"mediaType\":\"" + mediaType + "\",\"digest\":\"" + Digests.sha256(content) + "\",\"size\":"
        + content.length + more + "}";
  }

  private static void blob(Path directory, byte[] content) throws IOException {
    Files.write(directory.resolve("blobs/sha256").resolve(Digests.sha256(content).substring(7)), content);
  }

  /** The digest of the image that the layout's index.json names. */
  static String digest(Path directory) {
    return OciLayout.open(directory).image().digest();
  }
}
