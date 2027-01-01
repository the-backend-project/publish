package com.github.thxmasj.backend.publish;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureList;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.bc.BcPGPObjectFactory;
import org.bouncycastle.openpgp.operator.bc.BcPGPContentVerifierBuilderProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Deploying to Maven repositories and to Maven Central, and signing. */
class MavenTest {

  private static TestKeys keys;

  @TempDir
  Path directory;

  private HttpServer server;
  private final Map<String, byte[]> files = new ConcurrentHashMap<>();
  private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
  private final List<String> states = Collections.synchronizedList(new ArrayList<>());
  private volatile byte[] bundle;
  private volatile String portalAuthorization;
  private final ByteArrayOutputStream log = new ByteArrayOutputStream();

  @BeforeAll
  static void generateKeys() {
    keys = TestKeys.generate();
  }

  @BeforeEach
  void startServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
    server.createContext("/maven/", this::mavenRepository);
    server.createContext("/api/v1/publisher/", this::portal);
    server.start();
  }

  @AfterEach
  void stopServer() {
    server.stop(0);
  }

  private String url() {
    return "http://localhost:" + server.getAddress().getPort();
  }

  /** A Maven repository that takes files from the user user with the password token. */
  private void mavenRepository(HttpExchange exchange) throws IOException {
    String path = exchange.getRequestURI().getPath().substring("/maven/".length());
    requests.add(exchange.getRequestMethod() + " " + path);
    String expected = "Basic " + Base64.getEncoder().encodeToString("user:token".getBytes(StandardCharsets.UTF_8));
    if (!expected.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
      exchange.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"maven\"");
      exchange.sendResponseHeaders(401, -1);
      exchange.close();
      return;
    }
    switch (exchange.getRequestMethod()) {
      case "PUT" -> {
        files.put(path, exchange.getRequestBody().readAllBytes());
        exchange.sendResponseHeaders(201, -1);
      }
      case "GET", "HEAD" -> {
        byte[] file = files.get(path);
        if (file == null) {
          exchange.sendResponseHeaders(404, -1);
        } else {
          exchange.sendResponseHeaders(200, exchange.getRequestMethod().equals("HEAD") ? -1 : file.length);
          if (exchange.getRequestMethod().equals("GET")) {
            exchange.getResponseBody().write(file);
          }
        }
      }
      default -> exchange.sendResponseHeaders(405, -1);
    }
    exchange.close();
  }

  /** The Publisher API of the Central Portal, whose deployment goes through the states in {@link #states}. */
  private void portal(HttpExchange exchange) throws IOException {
    portalAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
    String path = exchange.getRequestURI().getPath();
    byte[] response;
    int status;
    if (path.endsWith("/upload")) {
      byte[] body = exchange.getRequestBody().readAllBytes();
      String boundary = exchange.getRequestHeaders().getFirst("Content-Type").split("boundary=")[1];
      String text = new String(body, StandardCharsets.ISO_8859_1);
      int start = text.indexOf("\r\n\r\n") + 4;
      int end = text.lastIndexOf("\r\n--" + boundary + "--");
      bundle = java.util.Arrays.copyOfRange(body, start, end);
      requests.add("upload " + exchange.getRequestURI().getQuery());
      status = 201;
      response = "deployment-1".getBytes(StandardCharsets.UTF_8);
    } else {
      String state = states.size() > 1 ? states.removeFirst() : states.getFirst();
      status = 200;
      response = ("{\"deploymentId\":\"deployment-1\",\"deploymentState\":\"" + state + "\""
          + (state.equals("FAILED") ? ",\"errors\":{\"pkg:maven/a/b@1\":[\"Missing signature\"]}" : "") + "}")
          .getBytes(StandardCharsets.UTF_8);
    }
    exchange.sendResponseHeaders(status, response.length);
    exchange.getResponseBody().write(response);
    exchange.close();
  }

  private StagedRepository stage(boolean withSourcesAndJavadoc) throws IOException {
    Path version = Files.createDirectories(directory.resolve("staging/com/example/lib/lib/1.2.0"));
    Files.writeString(version.resolve("lib-1.2.0.pom"), "<project><artifactId>lib</artifactId></project>");
    Files.writeString(version.resolve("lib-1.2.0.jar"), "jar");
    Files.writeString(version.resolve("lib-1.2.0.jar.sha1"), "staged checksum, left out");
    if (withSourcesAndJavadoc) {
      Files.writeString(version.resolve("lib-1.2.0-sources.jar"), "sources");
      Files.writeString(version.resolve("lib-1.2.0-javadoc.jar"), "javadoc");
    }
    Files.writeString(version.getParent().resolve("maven-metadata.xml"), "<metadata/>");
    return StagedRepository.open(directory.resolve("staging"));
  }

  private PrintStream out() {
    return new PrintStream(log, true, StandardCharsets.UTF_8);
  }

  @Test
  void readsTheStagedArtifacts() throws IOException {
    StagedRepository staged = stage(true);

    assertEquals(
        List.of("com.example.lib:lib:jar:javadoc:1.2.0", "com.example.lib:lib:jar:sources:1.2.0",
            "com.example.lib:lib:jar:1.2.0", "com.example.lib:lib:pom:1.2.0"),
        staged.artifacts().stream().map(StagedRepository.Artifact::coordinates).toList());
  }

  @Test
  void refusesASnapshot() throws IOException {
    Path version = Files.createDirectories(directory.resolve("staging/com/example/lib/1.0-SNAPSHOT"));
    Files.writeString(version.resolve("lib-1.0-20270101.120000-1.jar"), "jar");

    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> StagedRepository.open(directory.resolve("staging")));

    assertTrue(e.getMessage().contains("is of a snapshot version"), e.getMessage());
  }

  @Test
  void refusesAFileNotNamedAsMavenNamesIt() throws IOException {
    Path version = Files.createDirectories(directory.resolve("staging/com/example/lib/1.0"));
    Files.writeString(version.resolve("other-1.0.jar"), "jar");

    assertThrows(IllegalArgumentException.class, () -> StagedRepository.open(directory.resolve("staging")));
  }

  @Test
  void deploysToAMavenRepositoryWithChecksumsAndMetadata() throws IOException {
    StagedRepository staged = stage(false);

    new MavenDeployer(out()).deploy(staged, new MavenDeployer.Repository("github", url() + "/maven", "user", "token"));

    String prefix = "com/example/lib/lib/1.2.0/lib-1.2.0";
    assertEquals("jar", new String(files.get(prefix + ".jar"), StandardCharsets.UTF_8));
    assertEquals(Digests.hex("SHA-1", "jar".getBytes(StandardCharsets.UTF_8)),
        new String(files.get(prefix + ".jar.sha1"), StandardCharsets.UTF_8));
    assertTrue(files.containsKey(prefix + ".pom"));
    assertTrue(new String(files.get("com/example/lib/lib/maven-metadata.xml"), StandardCharsets.UTF_8)
        .contains("<version>1.2.0</version>"));
    assertTrue(log.toString().contains("Deployed com.example.lib:lib:jar:1.2.0 to github"));
  }

  @Test
  void failsToDeployWithTheWrongLogin() throws IOException {
    StagedRepository staged = stage(false);

    IllegalStateException e = assertThrows(IllegalStateException.class, () -> new MavenDeployer(out())
        .deploy(staged, new MavenDeployer.Repository("github", url() + "/maven", "user", "wrong")));

    assertTrue(e.getMessage().startsWith("Deploying to github"), e.getMessage());
  }

  @Test
  void signsAsGpgDoes() throws Exception {
    Signer signer = Signer.of(keys.armoredSecretKey, TestKeys.PASSPHRASE);
    byte[] content = "content".getBytes(StandardCharsets.UTF_8);

    byte[] signature = signer.sign(content);

    assertTrue(new String(signature, StandardCharsets.US_ASCII).startsWith("-----BEGIN PGP SIGNATURE-----"));
    assertTrue(verifies(signature, content));
    assertFalse(verifies(signature, "other".getBytes(StandardCharsets.UTF_8)));
    assertEquals(String.format("%016X", keys.publicKey.getKeyID()), signer.keyId());
  }

  @Test
  void refusesTheWrongPassphrase() {
    assertThrows(IllegalArgumentException.class, () -> Signer.of(keys.armoredSecretKey, "wrong"));
  }

  @Test
  void publishesToMavenCentral() throws Exception {
    StagedRepository staged = stage(true);
    states.addAll(List.of("PENDING", "VALIDATING", "PUBLISHING", "PUBLISHED"));

    String deployment = portal().publish(staged, "lib 1.2.0", CentralPortal.Publishing.AUTOMATIC);

    assertEquals("deployment-1", deployment);
    assertEquals("upload name=lib+1.2.0&publishingType=AUTOMATIC", requests.getFirst());
    assertEquals("Bearer " + Base64.getEncoder().encodeToString("central-user:central-token".getBytes(StandardCharsets.UTF_8)),
        portalAuthorization);
    Map<String, byte[]> entries = unzip(bundle);
    String jar = "com/example/lib/lib/1.2.0/lib-1.2.0.jar";
    assertEquals(4 * 6, entries.size());
    assertEquals("jar", new String(entries.get(jar), StandardCharsets.UTF_8));
    assertEquals(Digests.hex("MD5", "jar".getBytes(StandardCharsets.UTF_8)), new String(entries.get(jar + ".md5"), StandardCharsets.US_ASCII));
    assertTrue(verifies(entries.get(jar + ".asc"), entries.get(jar)));
    assertFalse(entries.containsKey(jar + ".sha1.asc"));
    assertTrue(log.toString().contains("The deployment deployment-1 is PUBLISHED"));
  }

  @Test
  void waitsOnlyForValidationWhenSomeonePublishesInThePortal() throws IOException {
    StagedRepository staged = stage(true);
    states.addAll(List.of("VALIDATING", "VALIDATED"));

    portal().publish(staged, "lib", CentralPortal.Publishing.USER_MANAGED);

    assertEquals("upload name=lib&publishingType=USER_MANAGED", requests.getFirst());
  }

  @Test
  void reportsWhatTheCentralPortalRefused() throws IOException {
    StagedRepository staged = stage(true);
    states.addAll(List.of("VALIDATING", "FAILED"));

    IllegalStateException e = assertThrows(IllegalStateException.class,
        () -> portal().publish(staged, "lib", CentralPortal.Publishing.AUTOMATIC));

    assertTrue(e.getMessage().contains("Missing signature"), e.getMessage());
  }

  @Test
  void refusesAJarWithoutSourcesAndJavadocBeforeUploading() throws IOException {
    StagedRepository staged = stage(false);

    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> portal().publish(staged, "lib", CentralPortal.Publishing.AUTOMATIC));

    assertTrue(e.getMessage().contains("com.example.lib:lib:1.2.0 has no sources jar; com.example.lib:lib:1.2.0 has no javadoc jar"),
        e.getMessage());
    assertTrue(requests.isEmpty());
  }

  private CentralPortal portal() {
    return new CentralPortal(URI.create(url()), "central-user", "central-token",
        Signer.of(keys.armoredSecretKey, TestKeys.PASSPHRASE), Duration.ZERO, Duration.ofMinutes(1), out());
  }

  private static boolean verifies(byte[] armoredSignature, byte[] content) throws Exception {
    try (InputStream in = PGPUtil.getDecoderStream(new ByteArrayInputStream(armoredSignature))) {
      PGPSignature signature = ((PGPSignatureList) new BcPGPObjectFactory(in).nextObject()).get(0);
      signature.init(new BcPGPContentVerifierBuilderProvider(), keys.publicKey);
      signature.update(content);
      return signature.verify();
    }
  }

  private static Map<String, byte[]> unzip(byte[] zip) throws IOException {
    Map<String, byte[]> entries = new TreeMap<>();
    try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
      for (ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
        entries.put(entry.getName(), in.readAllBytes());
      }
    }
    return entries;
  }
}
