package com.github.thxmasj.backend.publish;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The jars and poms a build staged in a directory in the layout of a Maven repository, as
 * {@code mvn deploy -DaltDeploymentRepository=staging::file:<dir>} writes them, which the tool then deploys to the
 * Maven repositories. The checksums and the metadata Maven wrote there are left out: each repository gets checksums,
 * metadata and signatures made for it. The versions are releases: a snapshot, whose files Maven names by the time of
 * the build, isn't published.
 */
final class StagedRepository {

  /**
   * A file of the build, as Maven names it.
   *
   * @param classifier the classifier, such as {@code sources}, or empty
   * @param extension  the extension, such as {@code jar} or {@code pom}
   * @param path       its path relative to the directory, which is its path in a Maven repository too
   * @param file       the file
   */
  record Artifact(
      String groupId,
      String artifactId,
      String version,
      String classifier,
      String extension,
      String path,
      Path file
  ) {

    String coordinates() {
      return groupId + ":" + artifactId + ":" + extension + (classifier.isEmpty() ? "" : ":" + classifier) + ":" + version;
    }
  }

  private static final Set<String> LEFT_OUT = Set.of(".md5", ".sha1", ".sha256", ".sha512", ".asc");

  private final Path directory;
  private final List<Artifact> artifacts;

  private StagedRepository(Path directory, List<Artifact> artifacts) {
    this.directory = directory;
    this.artifacts = artifacts;
  }

  static StagedRepository open(Path directory) {
    if (!Files.isDirectory(directory)) {
      throw new IllegalArgumentException(directory + " is not a directory");
    }
    try (Stream<Path> files = Files.walk(directory)) {
      List<Artifact> artifacts = files
          .filter(Files::isRegularFile)
          .filter(file -> !isLeftOut(file.getFileName().toString()))
          .map(file -> artifact(directory, file))
          .sorted(Comparator.comparing(Artifact::path))
          .toList();
      if (artifacts.isEmpty()) {
        throw new IllegalArgumentException(directory + " has no artifacts: stage them with"
            + " mvn deploy -DaltDeploymentRepository=staging::file:" + directory);
      }
      return new StagedRepository(directory, artifacts);
    } catch (IOException e) {
      throw new UncheckedIOException("Reading " + directory, e);
    }
  }

  List<Artifact> artifacts() {
    return artifacts;
  }

  @Override
  public String toString() {
    return directory.toString();
  }

  private static boolean isLeftOut(String name) {
    return name.startsWith("maven-metadata") || name.startsWith("_") || name.startsWith(".")
        || LEFT_OUT.stream().anyMatch(name::endsWith);
  }

  /** The artifact of a file at {@code <group path>/<artifact id>/<version>/<artifact id>-<version>[-<classifier>].<extension>}. */
  private static Artifact artifact(Path directory, Path file) {
    Path relative = directory.relativize(file);
    int count = relative.getNameCount();
    if (count < 4) {
      throw new IllegalArgumentException(file + " is not in the layout of a Maven repository");
    }
    String name = relative.getName(count - 1).toString();
    String version = relative.getName(count - 2).toString();
    String artifactId = relative.getName(count - 3).toString();
    String groupId = relative.subpath(0, count - 3).toString().replace(relative.getFileSystem().getSeparator(), ".");
    if (version.endsWith("-SNAPSHOT")) {
      throw new IllegalArgumentException(file + " is of a snapshot version: the tool publishes releases only, as"
          + " mvn versions:set -DnewVersion=<version> sets them");
    }
    String prefix = artifactId + "-" + version;
    if (!name.startsWith(prefix) || name.length() == prefix.length()) {
      throw new IllegalArgumentException(file + " is not named " + prefix + "[-<classifier>].<extension>, as Maven"
          + " names the files of " + groupId + ":" + artifactId + ":" + version);
    }
    String rest = name.substring(prefix.length());
    String classifier;
    String extension;
    if (rest.startsWith(".")) {
      classifier = "";
      extension = rest.substring(1);
    } else if (rest.startsWith("-") && rest.indexOf('.') > 1) {
      classifier = rest.substring(1, rest.indexOf('.'));
      extension = rest.substring(rest.indexOf('.') + 1);
    } else {
      throw new IllegalArgumentException(file + " is not named " + prefix + "[-<classifier>].<extension>");
    }
    return new Artifact(groupId, artifactId, version, classifier, extension,
        relative.toString().replace(relative.getFileSystem().getSeparator(), "/"), file);
  }
}
