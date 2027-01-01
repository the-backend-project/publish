package com.github.thxmasj.backend.publish;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * An image in an OCI image layout directory, as {@code docker buildx build --output type=oci,dest=<dir>,tar=false}
 * writes it: {@code index.json}, which names the image, and the blobs under {@code blobs/sha256}. The image is a
 * manifest, or an index of manifests, such as one with an attestation besides the image.
 */
final class OciLayout {

  /**
   * What a manifest or blob is, as a manifest or an index names it.
   *
   * @param mediaType   its media type
   * @param digest      its digest, {@code sha256:<hex>}
   * @param size        its size in bytes
   * @param annotations its annotations, such as the one an attestation manifest has
   */
  record Descriptor(String mediaType, String digest, long size, Map<String, Object> annotations) {

    static Descriptor of(Object json, String where) {
      Map<String, Object> object = Json.object(json, where);
      String digest = Json.string(object, "digest");
      if (digest == null || !digest.matches("sha256:[a-f0-9]{64}")) {
        throw new IllegalArgumentException(where + " has no digest sha256:<64 hex digits>");
      }
      Object size = object.get("size");
      if (!(size instanceof Long length) || length < 0) {
        throw new IllegalArgumentException(where + " has no size");
      }
      Object annotations = object.get("annotations");
      return new Descriptor(
          Json.string(object, "mediaType"),
          digest,
          length,
          annotations == null ? Map.of() : Json.object(annotations, where + ".annotations")
      );
    }

    /** Whether it is the manifest of an attestation of an image, such as its provenance, which has no labels. */
    boolean isAttestation() {
      return "attestation-manifest".equals(annotations.get("vnd.docker.reference.type"));
    }
  }

  private final Path directory;
  private final Descriptor image;

  private OciLayout(Path directory, Descriptor image) {
    this.directory = directory;
    this.image = image;
  }

  static OciLayout open(Path directory) {
    Path index = directory.resolve("index.json");
    if (!Files.isRegularFile(index)) {
      throw new IllegalArgumentException(directory + " is no OCI image layout: it has no index.json. Build the image"
          + " with docker buildx build --output type=oci,dest=" + directory + ",tar=false");
    }
    try {
      List<?> manifests = Json.list(Json.parseObject(Files.readString(index)).get("manifests"), "manifests");
      if (manifests.size() != 1) {
        throw new IllegalArgumentException(index + " names " + manifests.size() + " images, not one");
      }
      return new OciLayout(directory, Descriptor.of(manifests.getFirst(), index + " manifests[0]"));
    } catch (IOException e) {
      throw new UncheckedIOException("Reading " + index, e);
    }
  }

  /** The manifest, or index of manifests, of the image. */
  Descriptor image() {
    return image;
  }

  RegistryClient.Manifest manifest(Descriptor descriptor) {
    byte[] bytes;
    try {
      bytes = Files.readAllBytes(blob(descriptor.digest()));
    } catch (IOException e) {
      throw new UncheckedIOException("Reading the manifest " + descriptor.digest() + " of " + directory, e);
    }
    if (!Digests.sha256(bytes).equals(descriptor.digest())) {
      throw new IllegalStateException("The manifest " + descriptor.digest() + " of " + directory + " is corrupt");
    }
    String mediaType = descriptor.mediaType();
    if (mediaType == null) {
      mediaType = Json.string(Json.parseObject(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)), "mediaType");
    }
    if (mediaType == null) {
      throw new IllegalArgumentException("The manifest " + descriptor.digest() + " of " + directory + " has no media type");
    }
    return new RegistryClient.Manifest(mediaType, bytes);
  }

  /** The file of a blob, which must be there. */
  Path blob(String digest) {
    Path file = directory.resolve("blobs").resolve("sha256").resolve(digest.substring("sha256:".length()));
    if (!Files.isRegularFile(file)) {
      throw new IllegalArgumentException("The blob " + digest + " is missing from " + directory);
    }
    return file;
  }

  @Override
  public String toString() {
    return directory.toString();
  }
}
