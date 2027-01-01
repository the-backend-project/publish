package com.github.thxmasj.backend.publish;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pushes images to registries, from an OCI image layout that a build wrote, and copies images that are published from
 * one registry to another, by digest, without building or changing them: the copy has the digest of the original.
 */
final class Images {

  private final RegistryClient registries;
  private final PrintStream log;

  Images(RegistryClient registries, PrintStream log) {
    this.registries = registries;
    this.log = log;
  }

  /**
   * Checks that each image manifest of the layout has the labels, such as {@code org.opencontainers.image.source},
   * which links a package on ghcr.io to its repository. Attestations, which have no labels, aren't checked.
   */
  void checkLabels(OciLayout layout, Map<String, String> labels) {
    if (!labels.isEmpty()) {
      checkLabels(layout, layout.image(), labels);
    }
  }

  private void checkLabels(OciLayout layout, OciLayout.Descriptor descriptor, Map<String, String> expected) {
    RegistryClient.Manifest manifest = layout.manifest(descriptor);
    if (manifest.isIndex()) {
      for (OciLayout.Descriptor child : children(manifest, descriptor.digest())) {
        if (!child.isAttestation()) {
          checkLabels(layout, child, expected);
        }
      }
      return;
    }
    OciLayout.Descriptor config = OciLayout.Descriptor.of(manifest.json().get("config"), descriptor.digest() + " config");
    Map<String, Object> configJson;
    try {
      configJson = Json.parseObject(java.nio.file.Files.readString(layout.blob(config.digest())));
    } catch (IOException e) {
      throw new UncheckedIOException("Reading the configuration of " + descriptor.digest(), e);
    }
    Object containerConfig = configJson.get("config");
    Map<String, Object> labels = containerConfig == null ? Map.of()
        : Json.object(Json.object(containerConfig, "config").getOrDefault("Labels", Map.of()), "config.Labels");
    List<String> wrong = new ArrayList<>();
    expected.forEach((name, value) -> {
      if (!Objects.equals(labels.get(name), value)) {
        wrong.add(name + "=" + value + " (it has " + (labels.containsKey(name) ? labels.get(name) : "none") + ")");
      }
    });
    if (!wrong.isEmpty()) {
      throw new IllegalArgumentException("The image " + descriptor.digest() + " of " + layout
          + " lacks the labels " + String.join(", ", wrong) + ": build it with --label");
    }
  }

  /** Pushes the image of the layout as the target's tag, and returns its digest. */
  String push(OciLayout layout, ImageReference target) {
    String digest = push(layout, layout.image(), target);
    log.println("Pushed " + target + " as " + target.pinned(digest));
    return digest;
  }

  private String push(OciLayout layout, OciLayout.Descriptor descriptor, ImageReference target) {
    RegistryClient.Manifest manifest = layout.manifest(descriptor);
    if (manifest.isIndex()) {
      for (OciLayout.Descriptor child : children(manifest, descriptor.digest())) {
        push(layout, child, byDigest(target, child.digest()));
      }
    } else {
      for (OciLayout.Descriptor blob : blobs(manifest, descriptor.digest())) {
        if (registries.hasBlob(target.registry(), target.repository(), blob.digest())) {
          continue;
        }
        Path file = layout.blob(blob.digest());
        log.println("Uploading " + blob.digest() + " (" + blob.size() + " bytes) to " + target.registry() + "/"
            + target.repository());
        registries.uploadBlob(target.registry(), target.repository(), blob.digest(), blob.size(), () -> {
          try {
            return BodyPublishers.ofFile(file);
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        });
      }
    }
    return registries.putManifest(target, manifest);
  }

  /**
   * Copies the source image to the target, by digest: the manifests, the indexes and the blobs as they are. A blob the
   * target has already isn't copied, and one in another repository of the same registry is mounted rather than
   * uploaded. Returns the digest, which is the source's.
   */
  String copy(ImageReference source, ImageReference target) {
    RegistryClient.Manifest manifest = registries.manifest(source);
    String digest = copy(source, manifest, target);
    log.println("Copied " + source + " to " + target + " as " + target.pinned(digest));
    return digest;
  }

  private String copy(ImageReference source, RegistryClient.Manifest manifest, ImageReference target) {
    if (manifest.isIndex()) {
      for (OciLayout.Descriptor child : children(manifest, manifest.digest())) {
        RegistryClient.Manifest childManifest = registries.manifest(byDigest(source, child.digest()));
        copy(source, childManifest, byDigest(target, child.digest()));
      }
    } else {
      for (OciLayout.Descriptor blob : blobs(manifest, manifest.digest())) {
        copyBlob(source, target, blob);
      }
    }
    return registries.putManifest(target, manifest);
  }

  private void copyBlob(ImageReference source, ImageReference target, OciLayout.Descriptor blob) {
    if (registries.hasBlob(target.registry(), target.repository(), blob.digest())) {
      return;
    }
    if (source.registry().equals(target.registry())
        && registries.mountBlob(target.registry(), target.repository(), blob.digest(), source.repository())) {
      return;
    }
    log.println("Copying " + blob.digest() + " (" + blob.size() + " bytes) from " + source.registry() + "/"
        + source.repository() + " to " + target.registry() + "/" + target.repository());
    registries.uploadBlob(target.registry(), target.repository(), blob.digest(), blob.size(),
        () -> streamOf(source, blob));
  }

  private BodyPublisher streamOf(ImageReference source, OciLayout.Descriptor blob) {
    RegistryClient.BlobStream stream;
    try {
      stream = registries.blob(source.registry(), source.repository(), blob.digest());
    } catch (IOException e) {
      throw new UncheckedIOException("Reading the blob " + blob.digest() + " of " + source, e);
    }
    if (stream.length() >= 0 && stream.length() != blob.size()) {
      try {
        stream.content().close();
      } catch (IOException ignored) {
        // The length is what fails
      }
      throw new IllegalStateException("The blob " + blob.digest() + " of " + source + " has " + stream.length()
          + " bytes, not " + blob.size());
    }
    return BodyPublishers.ofInputStream(stream::content);
  }

  /** The digest of the image, such as the one a tag names now. */
  String digest(ImageReference image) {
    return registries.manifest(image).digest();
  }

  private static ImageReference byDigest(ImageReference image, String digest) {
    return new ImageReference(image.registry(), image.repository(), null, digest);
  }

  private static List<OciLayout.Descriptor> children(RegistryClient.Manifest index, String where) {
    List<OciLayout.Descriptor> children = new ArrayList<>();
    List<?> manifests = Json.list(index.json().get("manifests"), where + " manifests");
    for (int i = 0; i < manifests.size(); i++) {
      children.add(OciLayout.Descriptor.of(manifests.get(i), where + " manifests[" + i + "]"));
    }
    return children;
  }

  /** The configuration and the layers of an image manifest, each once. */
  private static List<OciLayout.Descriptor> blobs(RegistryClient.Manifest manifest, String where) {
    Map<String, Object> json = manifest.json();
    Map<String, OciLayout.Descriptor> blobs = new LinkedHashMap<>();
    OciLayout.Descriptor config = OciLayout.Descriptor.of(json.get("config"), where + " config");
    blobs.put(config.digest(), config);
    List<?> layers = Json.list(json.get("layers"), where + " layers");
    for (int i = 0; i < layers.size(); i++) {
      OciLayout.Descriptor layer = OciLayout.Descriptor.of(layers.get(i), where + " layers[" + i + "]");
      blobs.putIfAbsent(layer.digest(), layer);
    }
    return List.copyOf(blobs.values());
  }
}
