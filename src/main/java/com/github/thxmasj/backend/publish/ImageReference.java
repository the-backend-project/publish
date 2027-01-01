package com.github.thxmasj.backend.publish;

import java.util.regex.Pattern;

/**
 * An image in a registry, as {@code registry/repository:tag}, {@code registry/repository@digest} or both, such as
 * {@code ghcr.io/the-backend-project/kibitzer-api:0.3.0}. The registry is required: the tool never guesses Docker Hub.
 *
 * @param registry   the host of the registry, with its port if it has one, such as {@code ghcr.io} or
 *                   {@code localhost:5000}
 * @param repository the repository in the registry, such as {@code the-backend-project/kibitzer-api}
 * @param tag        the tag, or null
 * @param digest     the digest, such as {@code sha256:…}, or null
 */
record ImageReference(String registry, String repository, String tag, String digest) {

  private static final Pattern REPOSITORY = Pattern.compile("[a-z0-9]+(?:(?:[._]|__|-+)[a-z0-9]+)*(?:/[a-z0-9]+(?:(?:[._]|__|-+)[a-z0-9]+)*)*");
  private static final Pattern TAG = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");
  private static final Pattern DIGEST = Pattern.compile("sha256:[a-f0-9]{64}");

  ImageReference {
    if (tag == null && digest == null) {
      throw new IllegalArgumentException("The image " + registry + "/" + repository + " has neither tag nor digest");
    }
  }

  static ImageReference parse(String reference) {
    int slash = reference.indexOf('/');
    if (slash < 0) {
      throw new IllegalArgumentException("The image " + reference + " names no registry, such as ghcr.io/");
    }
    String registry = reference.substring(0, slash);
    if (!registry.contains(".") && !registry.contains(":") && !registry.equals("localhost")) {
      throw new IllegalArgumentException("The image " + reference + " names no registry, such as ghcr.io/");
    }
    String rest = reference.substring(slash + 1);
    String digest = null;
    int at = rest.indexOf('@');
    if (at >= 0) {
      digest = rest.substring(at + 1);
      rest = rest.substring(0, at);
      if (!DIGEST.matcher(digest).matches()) {
        throw new IllegalArgumentException("The digest of the image " + reference + " isn't sha256:<64 hex digits>");
      }
    }
    String tag = null;
    int colon = rest.lastIndexOf(':');
    if (colon >= 0) {
      tag = rest.substring(colon + 1);
      rest = rest.substring(0, colon);
      if (!TAG.matcher(tag).matches()) {
        throw new IllegalArgumentException("The tag of the image " + reference + " isn't valid");
      }
    }
    if (!REPOSITORY.matcher(rest).matches()) {
      throw new IllegalArgumentException("The repository of the image " + reference + " isn't valid");
    }
    if (tag == null && digest == null) {
      throw new IllegalArgumentException("The image " + reference + " has neither tag nor digest");
    }
    return new ImageReference(registry, rest, tag, digest);
  }

  /** The tag, or else the digest: what a manifest is pushed as or read by. */
  String tagOrDigest() {
    return tag != null ? tag : digest;
  }

  /** The image pinned by the given digest, as a deployment names it: {@code registry/repository@digest}. */
  String pinned(String digest) {
    return registry + "/" + repository + "@" + digest;
  }

  @Override
  public String toString() {
    return registry + "/" + repository + (tag != null ? ":" + tag : "") + (digest != null ? "@" + digest : "");
  }
}
