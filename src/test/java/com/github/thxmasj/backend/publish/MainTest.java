package com.github.thxmasj.backend.publish;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The command line, as a workflow runs it. */
class MainTest {

  @TempDir
  Path directory;

  private FakeRegistry registry;
  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final ByteArrayOutputStream err = new ByteArrayOutputStream();
  private Map<String, String> environment;

  @BeforeEach
  void setUp() throws IOException {
    registry = new FakeRegistry();
    Path docker = Files.createDirectories(directory.resolve("docker"));
    String auth = Base64.getEncoder().encodeToString(
        (FakeRegistry.USER + ":" + FakeRegistry.PASSWORD).getBytes(StandardCharsets.UTF_8));
    Files.writeString(docker.resolve("config.json"), "{\"auths\":{\"" + registry.host() + "\":{\"auth\":\"" + auth + "\"}}}");
    environment = Map.of(
        "DOCKER_CONFIG", docker.toString(),
        "GITHUB_STEP_SUMMARY", directory.resolve("summary.md").toString(),
        "GITHUB_OUTPUT", directory.resolve("output").toString()
    );
  }

  @AfterEach
  void tearDown() {
    registry.close();
  }

  private int run(String... args) {
    return Main.run(args, environment, new PrintStream(out, true, StandardCharsets.UTF_8),
        new PrintStream(err, true, StandardCharsets.UTF_8));
  }

  @Test
  void pushesAnImageAndReportsItsDigest() throws IOException {
    Path layout = TestLayouts.write(directory.resolve("image"), Map.of("org.opencontainers.image.version", "1.0.0"), true);
    String digest = TestLayouts.digest(layout);
    String first = registry.host() + "/o/api:1.0.0";
    String second = registry.host() + "/mirror/api:1.0.0";

    int status = run("push-image", "--layout", layout.toString(), "--to", first, "--to", second,
        "--label", "org.opencontainers.image.version=1.0.0", "--retry-delay", "0");

    assertEquals(0, status, err.toString());
    assertEquals(
        "Published `" + first + "` as `" + registry.host() + "/o/api@" + digest + "`\n"
            + "Published `" + second + "` as `" + registry.host() + "/mirror/api@" + digest + "`\n",
        Files.readString(directory.resolve("summary.md")));
    assertEquals(
        "digest=" + digest + "\nimages=" + registry.host() + "/o/api@" + digest + " " + registry.host() + "/mirror/api@" + digest + "\n",
        Files.readString(directory.resolve("output")));
  }

  @Test
  void copiesAnImageAndPrintsDigests() throws IOException {
    Path layout = TestLayouts.write(directory.resolve("image"), Map.of(), false);
    String digest = TestLayouts.digest(layout);
    assertEquals(0, run("push-image", "--layout", layout.toString(), "--to", registry.host() + "/o/api:1.0.0"), err.toString());

    assertEquals(0, run("copy-image", "--from", registry.host() + "/o/api:1.0.0", "--to", registry.host() + "/o/copy:1.0.0"), err.toString());
    assertEquals(0, run("digest", registry.host() + "/o/copy:1.0.0"), err.toString());

    assertTrue(out.toString().endsWith(registry.host() + "/o/copy@" + digest + "\n"), out.toString());
  }

  @Test
  void failsWithAnErrorForGitHubActions() throws IOException {
    Path layout = TestLayouts.write(directory.resolve("image"), Map.of(), false);

    int status = run("push-image", "--layout", layout.toString(), "--to", registry.host() + "/o/api:1.0.0",
        "--label", "org.opencontainers.image.version=1.0.0");

    assertEquals(1, status);
    assertTrue(err.toString().startsWith("::error::The image sha256:"), err.toString());
  }

  @Test
  void answersAWrongCommandLineWithTheUsage() {
    assertEquals(2, run("push-image", "--layout", "x", "--unknown", "y"));
    assertTrue(err.toString().startsWith("push-image has no option --unknown"), err.toString());
    assertTrue(err.toString().contains("Usage: publish <command> [options]"));
  }

  @Test
  void needsTheCredentialsOfMavenCentralBeforePublishingAnything() throws IOException {
    Path version = Files.createDirectories(directory.resolve("staging/com/example/lib/1.0.0"));
    Files.writeString(version.resolve("lib-1.0.0.pom"), "<project/>");

    int status = run("deploy-maven", "--staging", directory.resolve("staging").toString(), "--central",
        "--repository", "github=http://localhost:1/never");

    assertEquals(1, status);
    assertEquals("::error::The environment variable PUBLISH_GPG_KEY is not set\n", err.toString());
  }
}
