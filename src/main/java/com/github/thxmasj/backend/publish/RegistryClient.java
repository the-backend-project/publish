package com.github.thxmasj.backend.publish;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Talks to a registry with the OCI distribution API: reads and pushes manifests and blobs, mounts a blob from another
 * repository of the same registry, and logs in with the token flow of Docker's registries, which ghcr.io, Azure
 * Container Registry and Docker's own registry use. A registry on {@code localhost} is spoken to over plain HTTP, as a
 * registry in a test or a service container of a workflow is.
 */
final class RegistryClient {

  static final String OCI_INDEX = "application/vnd.oci.image.index.v1+json";
  static final String OCI_MANIFEST = "application/vnd.oci.image.manifest.v1+json";
  static final String DOCKER_LIST = "application/vnd.docker.distribution.manifest.list.v2+json";
  static final String DOCKER_MANIFEST = "application/vnd.docker.distribution.manifest.v2+json";
  private static final String ACCEPT_MANIFESTS = String.join(", ", OCI_INDEX, OCI_MANIFEST, DOCKER_LIST, DOCKER_MANIFEST);
  private static final Pattern CHALLENGE_PARAMETER = Pattern.compile("(\\w+)=\"([^\"]*)\"");

  /**
   * A manifest, or an index of manifests, as the bytes it is made of.
   *
   * @param mediaType its media type, which a registry is told when it is pushed
   * @param bytes     its bytes, whose SHA-256 is its digest
   */
  record Manifest(String mediaType, byte[] bytes) {

    String digest() {
      return Digests.sha256(bytes);
    }

    Map<String, Object> json() {
      return Json.parseObject(new String(bytes, StandardCharsets.UTF_8));
    }

    boolean isIndex() {
      return OCI_INDEX.equals(mediaType) || DOCKER_LIST.equals(mediaType);
    }
  }

  /** A response of a registry that the tool didn't expect. */
  static final class RegistryException extends RuntimeException {

    private final int status;

    RegistryException(String message, int status) {
      super(message);
      this.status = status;
    }

    int status() {
      return status;
    }

    /**
     * Whether trying again may help: a registry that is busy or failing for a while, or, for a write, one that denies
     * it, as ghcr.io does while it sets up a new package.
     */
    boolean passes(boolean write) {
      return status == 429 || status >= 500 || (write && (status == 401 || status == 403));
    }
  }

  private final HttpClient http;
  private final RegistryCredentials credentials;
  private final Retry retry;
  private final Map<String, String> authorizations = new ConcurrentHashMap<>();

  RegistryClient(RegistryCredentials credentials, Retry retry) {
    this(
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(ProxySelector.getDefault())
            .connectTimeout(Duration.ofSeconds(30))
            .build(),
        credentials,
        retry
    );
  }

  RegistryClient(HttpClient http, RegistryCredentials credentials, Retry retry) {
    this.http = http;
    this.credentials = credentials;
    this.retry = retry;
  }

  Manifest manifest(ImageReference image) {
    return retry.run("Reading the manifest of " + image, e -> passes(e, false), () -> {
      HttpResponse<byte[]> response = send(
          image.registry(),
          List.of(pull(image.repository())),
          () -> request(image.registry(), image.repository(), "/manifests/" + image.tagOrDigest())
              .header("Accept", ACCEPT_MANIFESTS)
              .GET(),
          BodyHandlers.ofByteArray()
      );
      expect(response, 200, "Reading the manifest of " + image);
      String mediaType = response.headers().firstValue("Content-Type").orElse("").split(";")[0].trim();
      Manifest manifest = new Manifest(mediaType, response.body());
      if (image.digest() != null && !image.digest().equals(manifest.digest())) {
        throw new IllegalStateException(
            "The manifest of " + image + " has the digest " + manifest.digest() + ", not the one asked for");
      }
      if (mediaType.isEmpty()) {
        String declared = Json.string(manifest.json(), "mediaType");
        return new Manifest(declared != null ? declared : OCI_MANIFEST, manifest.bytes());
      }
      return manifest;
    });
  }

  /** Pushes a manifest as the image's tag, or by its digest, and returns its digest. */
  String putManifest(ImageReference image, Manifest manifest) {
    return retry.run("Pushing the manifest of " + image, e -> passes(e, true), () -> {
      HttpResponse<String> response = send(
          image.registry(),
          List.of(push(image.repository())),
          () -> request(image.registry(), image.repository(), "/manifests/" + image.tagOrDigest())
              .header("Content-Type", manifest.mediaType())
              .PUT(BodyPublishers.ofByteArray(manifest.bytes())),
          BodyHandlers.ofString()
      );
      expect(response, 201, "Pushing the manifest of " + image);
      String digest = manifest.digest();
      Optional<String> reported = response.headers().firstValue("Docker-Content-Digest");
      if (reported.isPresent() && !reported.get().equals(digest)) {
        throw new IllegalStateException(
            "The registry took the manifest of " + image + " as " + reported.get() + ", not " + digest);
      }
      return digest;
    });
  }

  boolean hasBlob(String registry, String repository, String digest) {
    return retry.run("Looking up the blob " + digest + " in " + registry + "/" + repository, e -> passes(e, false), () -> {
      HttpResponse<Void> response = send(
          registry,
          List.of(push(repository)),
          () -> request(registry, repository, "/blobs/" + digest).method("HEAD", BodyPublishers.noBody()),
          BodyHandlers.discarding()
      );
      if (response.statusCode() == 404) {
        return false;
      }
      expect(response, 200, "Looking up the blob " + digest + " in " + registry + "/" + repository);
      return true;
    });
  }

  /**
   * Mounts a blob from another repository of the same registry, without uploading it. Returns false if the registry
   * didn't, as when the blob isn't there or the login can't read it, and the blob has to be uploaded.
   */
  boolean mountBlob(String registry, String repository, String digest, String fromRepository) {
    return retry.run("Mounting the blob " + digest + " in " + registry + "/" + repository, e -> passes(e, true), () -> {
      HttpResponse<Void> response = send(
          registry,
          List.of(push(repository), pull(fromRepository)),
          () -> request(
              registry,
              repository,
              "/blobs/uploads/?mount=" + encode(digest) + "&from=" + encode(fromRepository)
          ).POST(BodyPublishers.noBody()),
          BodyHandlers.discarding()
      );
      if (response.statusCode() == 201) {
        return true;
      }
      // 202 starts an upload instead, which is left to expire
      expect(response, 202, "Mounting the blob " + digest + " in " + registry + "/" + repository);
      return false;
    });
  }

  /**
   * Uploads a blob in one request. The body is made again for each attempt.
   *
   * @param body the content of the blob, of exactly {@code size} bytes
   */
  void uploadBlob(String registry, String repository, String digest, long size, Supplier<BodyPublisher> body) {
    retry.run("Uploading the blob " + digest + " to " + registry + "/" + repository, e -> passes(e, true), () -> {
      HttpResponse<Void> started = send(
          registry,
          List.of(push(repository)),
          () -> request(registry, repository, "/blobs/uploads/").POST(BodyPublishers.noBody()),
          BodyHandlers.discarding()
      );
      expect(started, 202, "Starting the upload of the blob " + digest + " to " + registry + "/" + repository);
      String location = started.headers().firstValue("Location").orElseThrow(() -> new RegistryException(
          "The registry " + registry + " started an upload without a Location", started.statusCode()));
      URI uploadUri = started.request().uri().resolve(location);
      String separator = uploadUri.getRawQuery() == null ? "?" : "&";
      URI putUri = URI.create(uploadUri + separator + "digest=" + encode(digest));
      HttpResponse<String> response = send(
          registry,
          List.of(push(repository)),
          () -> HttpRequest.newBuilder(putUri)
              .timeout(Duration.ofMinutes(30))
              .header("Content-Type", "application/octet-stream")
              .PUT(BodyPublishers.fromPublisher(body.get(), size)),
          BodyHandlers.ofString()
      );
      expect(response, 201, "Uploading the blob " + digest + " to " + registry + "/" + repository);
      return null;
    });
  }

  /**
   * Opens a blob for reading, following a redirect to the storage of the registry without the registry's
   * authorization, which the storage would refuse. The caller closes the stream.
   */
  BlobStream blob(String registry, String repository, String digest) throws IOException {
    HttpResponse<InputStream> response = send(
        registry,
        List.of(pull(repository)),
        () -> request(registry, repository, "/blobs/" + digest).GET(),
        BodyHandlers.ofInputStream()
    );
    for (int redirects = 0; isRedirect(response.statusCode()) && redirects < 5; redirects++) {
      response.body().close();
      URI location = response.request().uri().resolve(response.headers().firstValue("Location").orElseThrow());
      response = sendOrThrow(HttpRequest.newBuilder(location).timeout(Duration.ofMinutes(30)).GET().build(),
          BodyHandlers.ofInputStream());
    }
    if (response.statusCode() != 200) {
      String body;
      try (InputStream in = response.body()) {
        body = new String(in.readNBytes(1000), StandardCharsets.UTF_8);
      }
      throw new RegistryException("Reading the blob " + digest + " of " + registry + "/" + repository
          + " answered " + response.statusCode() + ": " + body, response.statusCode());
    }
    long length = response.headers().firstValueAsLong("Content-Length").orElse(-1);
    return new BlobStream(response.body(), length);
  }

  /**
   * A blob being read.
   *
   * @param content its bytes
   * @param length  its length, or -1 if the registry didn't say
   */
  record BlobStream(InputStream content, long length) {
  }

  private static boolean passes(RuntimeException e, boolean write) {
    return e instanceof RegistryException registryException && registryException.passes(write);
  }

  private static boolean isRedirect(int status) {
    return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
  }

  private static String pull(String repository) {
    return "repository:" + repository + ":pull";
  }

  private static String push(String repository) {
    return "repository:" + repository + ":pull,push";
  }

  private static HttpRequest.Builder request(String registry, String repository, String path) {
    return HttpRequest.newBuilder(URI.create(baseUri(registry) + "/v2/" + repository + path))
        .timeout(Duration.ofMinutes(5));
  }

  static String baseUri(String registry) {
    String host = registry.startsWith("[") ? registry.substring(0, registry.indexOf(']') + 1)
        : registry.contains(":") ? registry.substring(0, registry.indexOf(':')) : registry;
    boolean local = host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]");
    return (local ? "http://" : "https://") + registry;
  }

  /**
   * Sends a request with the authorization for the scopes, logging in first if the registry asks for it. The request
   * is built again for the second attempt, after logging in.
   */
  private <T> HttpResponse<T> send(
      String registry,
      List<String> scopes,
      Supplier<HttpRequest.Builder> request,
      BodyHandler<T> handler
  ) throws IOException {
    String key = registry + " " + String.join(" ", scopes);
    HttpResponse<T> response = sendOrThrow(authorize(request.get(), authorizations.get(key)).build(), handler);
    if (response.statusCode() != 401) {
      return response;
    }
    discard(response);
    String challenge = response.headers().firstValue("WWW-Authenticate").orElseThrow(() -> new RegistryException(
        "The registry " + registry + " answered 401 without saying how to log in", 401));
    String authorization = logIn(registry, scopes, challenge);
    authorizations.put(key, authorization);
    return sendOrThrow(authorize(request.get(), authorization).build(), handler);
  }

  private static HttpRequest.Builder authorize(HttpRequest.Builder request, String authorization) {
    return authorization != null ? request.header("Authorization", authorization) : request;
  }

  private String logIn(String registry, List<String> scopes, String challenge) throws IOException {
    Optional<RegistryCredentials.Login> login = credentials.login(registry);
    String scheme = challenge.trim().split("\\s+", 2)[0];
    if (scheme.equalsIgnoreCase("Basic")) {
      RegistryCredentials.Login basic = login.filter(l -> l.password() != null).orElseThrow(() -> new RegistryException(
          "The registry " + registry + " asks for a login, and there is none: log in with docker login", 401));
      return basicAuthorization(basic.username(), basic.password());
    }
    if (!scheme.equalsIgnoreCase("Bearer")) {
      throw new RegistryException("The registry " + registry + " asks for an unknown login: " + challenge, 401);
    }
    Map<String, String> parameters = new LinkedHashMap<>();
    Matcher matcher = CHALLENGE_PARAMETER.matcher(challenge);
    while (matcher.find()) {
      parameters.put(matcher.group(1), matcher.group(2));
    }
    String realm = parameters.get("realm");
    if (realm == null) {
      throw new RegistryException("The registry " + registry + " asks for a token without a realm: " + challenge, 401);
    }
    String service = parameters.get("service");
    HttpResponse<String> response;
    if (login.isPresent() && login.get().identityToken() != null) {
      // A refresh token, exchanged with OAuth 2, as Azure Container Registry does for az acr login
      StringBuilder form = new StringBuilder("grant_type=refresh_token&refresh_token=")
          .append(encode(login.get().identityToken()));
      if (service != null) {
        form.append("&service=").append(encode(service));
      }
      for (String scope : scopes) {
        form.append("&scope=").append(encode(scope));
      }
      response = sendOrThrow(
          HttpRequest.newBuilder(URI.create(realm))
              .timeout(Duration.ofMinutes(1))
              .header("Content-Type", "application/x-www-form-urlencoded")
              .POST(BodyPublishers.ofString(form.toString()))
              .build(),
          BodyHandlers.ofString()
      );
    } else {
      String query = scopes.stream().map(scope -> "scope=" + encode(scope)).collect(Collectors.joining("&"));
      if (service != null) {
        query = "service=" + encode(service) + "&" + query;
      }
      HttpRequest.Builder tokenRequest = HttpRequest.newBuilder(URI.create(realm + (realm.contains("?") ? "&" : "?") + query))
          .timeout(Duration.ofMinutes(1))
          .GET();
      login.filter(l -> l.password() != null)
          .ifPresent(l -> tokenRequest.header("Authorization", basicAuthorization(l.username(), l.password())));
      response = sendOrThrow(tokenRequest.build(), BodyHandlers.ofString());
    }
    if (response.statusCode() != 200) {
      throw new RegistryException("Logging in to " + registry + " for " + String.join(" ", scopes) + " answered "
          + response.statusCode() + (login.isEmpty() ? ", with no login for it: log in with docker login" : "")
          + ": " + abbreviate(response.body()), response.statusCode() == 401 ? 401 : response.statusCode());
    }
    Map<String, Object> token = Json.parseObject(response.body());
    String value = Json.string(token, "token");
    if (value == null || value.isEmpty()) {
      value = Json.string(token, "access_token");
    }
    if (value == null || value.isEmpty()) {
      throw new RegistryException("Logging in to " + registry + " gave no token", 401);
    }
    return "Bearer " + value;
  }

  private <T> HttpResponse<T> sendOrThrow(HttpRequest request, BodyHandler<T> handler) throws IOException {
    try {
      return http.send(request, handler);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted: " + request.method() + " " + request.uri(), e);
    }
  }

  private static void expect(HttpResponse<?> response, int status, String what) {
    if (response.statusCode() != status) {
      Object body = response.body();
      String text = body instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8)
          : body instanceof String string ? string : "";
      throw new RegistryException(
          what + " answered " + response.statusCode() + (text.isEmpty() ? "" : ": " + abbreviate(text)),
          response.statusCode());
    }
  }

  private static void discard(HttpResponse<?> response) {
    if (response.body() instanceof InputStream in) {
      try {
        in.close();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  private static String basicAuthorization(String username, String password) {
    String user = username != null ? username : "";
    return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String abbreviate(String text) {
    String oneLine = text.replaceAll("\\s+", " ").trim();
    return oneLine.length() > 500 ? oneLine.substring(0, 500) + "…" : oneLine;
  }
}
