package com.github.thxmasj.backend.publish;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Publishes the staged artifacts to Maven Central through the Central Portal's Publisher API: a bundle of the files,
 * each signed and with its checksums, which the Portal validates and publishes. The Portal requires a namespace that
 * the account has verified, such as {@code io.github.<owner>}, and of a jar its sources, its Javadoc and a pom with
 * a name, a description, a URL, a license, developers and SCM, which it checks.
 *
 * @see <a href="https://central.sonatype.org/publish/publish-portal-api/">Publishing By Using the Portal Publisher API</a>
 */
final class CentralPortal {

  static final String URL = "https://central.sonatype.com";

  /** How the Portal publishes a bundle it validated. */
  enum Publishing {
    /** It publishes the bundle once it is valid. */
    AUTOMATIC,
    /** It waits for someone to publish the bundle in the Portal, or to drop it. */
    USER_MANAGED
  }

  private static final Set<String> FAILED = Set.of("FAILED");
  private static final Set<String> IN_PROGRESS = Set.of("PENDING", "VALIDATING", "PUBLISHING");

  private final HttpClient http;
  private final URI url;
  private final String authorization;
  private final Signer signer;
  private final Duration poll;
  private final Duration timeout;
  private final PrintStream log;

  /**
   * @param url      the Portal, {@link #URL} but in a test
   * @param username the user name of a user token of the Portal
   * @param password the password of the token
   * @param poll     how often to ask whether the bundle is published
   * @param timeout  how long to wait for it
   */
  CentralPortal(URI url, String username, String password, Signer signer, Duration poll, Duration timeout, PrintStream log) {
    this.http = HttpClient.newBuilder().proxy(ProxySelector.getDefault()).connectTimeout(Duration.ofSeconds(30)).build();
    this.url = url;
    this.authorization = "Bearer " + Base64.getEncoder()
        .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
    this.signer = signer;
    this.poll = poll;
    this.timeout = timeout;
    this.log = log;
  }

  /**
   * Uploads the bundle and waits until the Portal has published it, or, when someone publishes it in the Portal, until
   * it has validated it. Returns the id of the deployment in the Portal.
   */
  String publish(StagedRepository staged, String name, Publishing publishing) {
    checkRequiredFiles(staged);
    byte[] bundle = bundle(staged);
    String deployment = upload(name, publishing, bundle);
    log.println("Uploaded the bundle " + name + " to the Central Portal as the deployment " + deployment
        + ", signed with the key " + signer.keyId());
    String awaited = publishing == Publishing.AUTOMATIC ? "PUBLISHED" : "VALIDATED";
    Instant deadline = Instant.now().plus(timeout);
    String last = null;
    while (true) {
      Map<String, Object> status = status(deployment);
      String state = Json.string(status, "deploymentState");
      if (!state.equals(last)) {
        log.println("The deployment " + deployment + " is " + state);
        last = state;
      }
      if (state.equals(awaited) || state.equals("PUBLISHED")) {
        return deployment;
      }
      if (FAILED.contains(state)) {
        throw new IllegalStateException("The Central Portal refused the deployment " + deployment + ": "
            + status.getOrDefault("errors", Map.of()));
      }
      if (!IN_PROGRESS.contains(state) && !state.equals("VALIDATED")) {
        throw new IllegalStateException("The deployment " + deployment + " is " + state + ", which the tool doesn't know");
      }
      if (Instant.now().isAfter(deadline)) {
        throw new IllegalStateException("The deployment " + deployment + " is still " + state + " after "
            + timeout.toMinutes() + " minutes: see https://central.sonatype.com/publishing/deployments");
      }
      sleep(poll);
    }
  }

  /** Fails, before uploading, if a jar lacks its sources or Javadoc, or an artifact its pom. */
  static void checkRequiredFiles(StagedRepository staged) {
    Map<String, List<StagedRepository.Artifact>> byVersion = staged.artifacts().stream()
        .collect(Collectors.groupingBy(a -> a.groupId() + ":" + a.artifactId() + ":" + a.version(), TreeMap::new,
            Collectors.toList()));
    List<String> missing = new ArrayList<>();
    byVersion.forEach((coordinates, artifacts) -> {
      boolean pom = artifacts.stream().anyMatch(a -> a.classifier().isEmpty() && a.extension().equals("pom"));
      boolean jar = artifacts.stream().anyMatch(a -> a.classifier().isEmpty() && a.extension().equals("jar"));
      if (!pom) {
        missing.add(coordinates + " has no pom");
      }
      if (jar) {
        for (String classifier : List.of("sources", "javadoc")) {
          if (artifacts.stream().noneMatch(a -> a.classifier().equals(classifier) && a.extension().equals("jar"))) {
            missing.add(coordinates + " has no " + classifier + " jar");
          }
        }
      }
    });
    if (!missing.isEmpty()) {
      throw new IllegalArgumentException("Maven Central requires what is missing: " + String.join("; ", missing));
    }
  }

  /** The zip the Portal takes: each file at its path in a Maven repository, with its signature and checksums. */
  byte[] bundle(StagedRepository staged) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
      for (StagedRepository.Artifact artifact : staged.artifacts()) {
        byte[] content = Files.readAllBytes(artifact.file());
        add(zip, artifact.path(), content);
        add(zip, artifact.path() + ".asc", signer.sign(content));
        add(zip, artifact.path() + ".md5", Digests.hex("MD5", content).getBytes(StandardCharsets.US_ASCII));
        add(zip, artifact.path() + ".sha1", Digests.hex("SHA-1", content).getBytes(StandardCharsets.US_ASCII));
        add(zip, artifact.path() + ".sha256", Digests.hex("SHA-256", content).getBytes(StandardCharsets.US_ASCII));
        add(zip, artifact.path() + ".sha512", Digests.hex("SHA-512", content).getBytes(StandardCharsets.US_ASCII));
      }
    } catch (IOException e) {
      throw new UncheckedIOException("Bundling " + staged, e);
    }
    return bytes.toByteArray();
  }

  private static void add(ZipOutputStream zip, String path, byte[] content) throws IOException {
    zip.putNextEntry(new ZipEntry(path));
    zip.write(content);
    zip.closeEntry();
  }

  private String upload(String name, Publishing publishing, byte[] bundle) {
    String boundary = "publish-" + UUID.randomUUID();
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    body.writeBytes(("--" + boundary + "\r\n"
        + "Content-Disposition: form-data; name=\"bundle\"; filename=\"bundle.zip\"\r\n"
        + "Content-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
    body.writeBytes(bundle);
    body.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
    HttpResponse<String> response = send(HttpRequest.newBuilder(url.resolve("/api/v1/publisher/upload?name="
            + URLEncoder.encode(name, StandardCharsets.UTF_8) + "&publishingType=" + publishing.name()))
        .timeout(Duration.ofMinutes(10))
        .header("Authorization", authorization)
        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
        .POST(BodyPublishers.ofByteArray(body.toByteArray()))
        .build());
    if (response.statusCode() != 201) {
      throw new IllegalStateException("The Central Portal refused the bundle " + name + ": " + response.statusCode()
          + " " + response.body());
    }
    return response.body().trim();
  }

  private Map<String, Object> status(String deployment) {
    HttpResponse<String> response = send(HttpRequest.newBuilder(url.resolve("/api/v1/publisher/status?id="
            + URLEncoder.encode(deployment, StandardCharsets.UTF_8)))
        .timeout(Duration.ofMinutes(1))
        .header("Authorization", authorization)
        .POST(BodyPublishers.noBody())
        .build());
    if (response.statusCode() != 200) {
      throw new IllegalStateException("Asking the Central Portal about the deployment " + deployment + " answered "
          + response.statusCode() + " " + response.body());
    }
    return Json.parseObject(response.body());
  }

  private HttpResponse<String> send(HttpRequest request) {
    try {
      return http.send(request, BodyHandlers.ofString());
    } catch (IOException e) {
      throw new UncheckedIOException(request.method() + " " + request.uri() + " failed", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted", e);
    }
  }

  private static void sleep(Duration duration) {
    try {
      Thread.sleep(duration);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted", e);
    }
  }
}
