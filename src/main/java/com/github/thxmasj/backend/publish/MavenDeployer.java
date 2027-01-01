package com.github.thxmasj.backend.publish;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.deployment.DeployRequest;
import org.eclipse.aether.deployment.DeploymentException;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.eclipse.aether.util.repository.AuthenticationBuilder;

/**
 * Deploys the staged artifacts to a Maven repository, such as GitHub Packages, with Maven Resolver, as
 * {@code mvn deploy} does: each file with its checksums, and the metadata of the artifacts merged with what the
 * repository has.
 */
final class MavenDeployer {

  /**
   * A Maven repository to deploy to.
   *
   * @param id       its id, which names it in the report and its credentials in the environment
   * @param url      its URL, such as {@code https://maven.pkg.github.com/the-backend-project/deploy-azure}
   * @param username the user name, or null to deploy without a login
   * @param password the password or token, or null
   */
  record Repository(String id, String url, String username, String password) {

    @Override
    public String toString() {
      return id + " (" + url + ")";
    }
  }

  private final PrintStream log;

  MavenDeployer(PrintStream log) {
    this.log = log;
  }

  void deploy(StagedRepository staged, Repository repository) {
    RemoteRepository.Builder remote = new RemoteRepository.Builder(repository.id(), "default", repository.url());
    if (repository.username() != null) {
      remote.setAuthentication(new AuthenticationBuilder()
          .addUsername(repository.username())
          .addPassword(repository.password())
          .build());
    }
    DeployRequest request = new DeployRequest().setRepository(remote.build());
    for (StagedRepository.Artifact artifact : staged.artifacts()) {
      request.addArtifact(new DefaultArtifact(
          artifact.groupId(),
          artifact.artifactId(),
          artifact.classifier(),
          artifact.extension(),
          artifact.version()
      ).setPath(artifact.file()));
    }
    Path localRepository = temporaryDirectory();
    RepositorySystem system = new RepositorySystemSupplier().get();
    try (RepositorySystemSession.CloseableSession session = system.createSessionBuilder()
        .withLocalRepositoryBaseDirectories(localRepository)
        .setSystemProperties(System.getProperties())
        .setConfigProperties(System.getProperties())
        .build()) {
      system.deploy(session, request);
    } catch (DeploymentException e) {
      throw new IllegalStateException("Deploying to " + repository + " failed: " + e.getMessage(), e);
    } finally {
      system.shutdown();
      delete(localRepository);
    }
    for (StagedRepository.Artifact artifact : staged.artifacts()) {
      log.println("Deployed " + artifact.coordinates() + " to " + repository.id());
    }
  }

  private static Path temporaryDirectory() {
    try {
      return Files.createTempDirectory("publish-maven");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void delete(Path directory) {
    try (Stream<Path> files = Files.walk(directory)) {
      files.sorted(Comparator.reverseOrder()).forEach(file -> file.toFile().delete());
    } catch (IOException ignored) {
      // A temporary directory
    }
  }
}
