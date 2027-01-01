package com.github.thxmasj.backend.publish;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A registry for the tests, with the parts of the OCI distribution API the tool uses, and the token flow of Docker's
 * registries: a request without a token is answered 401 with a challenge, and the token endpoint gives a token for the
 * scopes asked for, to the user {@code user} with the password {@code secret}, or for the refresh token
 * {@code refresh}. A blob is read from storage that a redirect points to, which refuses the registry's authorization,
 * as the storage of ghcr.io does.
 */
final class FakeRegistry implements AutoCloseable {

  static final String USER = "user";
  static final String PASSWORD = "secret";
  static final String REFRESH_TOKEN = "refresh";

  private final HttpServer server;
  /** The blobs of each repository, by digest. */
  final Map<String, Map<String, byte[]>> blobs = new ConcurrentHashMap<>();
  /** The manifests of each repository, by tag and by digest. */
  final Map<String, Map<String, byte[]>> manifests = new ConcurrentHashMap<>();
  final Map<String, String> manifestTypes = new ConcurrentHashMap<>();
  /** The scopes of each token given out. */
  private final Map<String, Set<String>> tokens = new ConcurrentHashMap<>();
  private final Map<String, String> uploads = new ConcurrentHashMap<>();
  /** The requests, as "METHOD path". */
  final List<String> requests = Collections.synchronizedList(new ArrayList<>());
  /** How many pushes of a manifest to deny with 403 before taking one. */
  final AtomicInteger manifestDenials = new AtomicInteger();
  final AtomicInteger mounts = new AtomicInteger();
  final AtomicInteger uploadsDone = new AtomicInteger();

  FakeRegistry() {
    try {
      server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    server.createContext("/token", this::token);
    server.createContext("/storage/", this::storage);
    server.createContext("/v2/", this::registry);
    server.start();
  }

  /** The registry as an image reference names it, {@code localhost:<port>}. */
  String host() {
    return "localhost:" + server.getAddress().getPort();
  }

  @Override
  public void close() {
    server.stop(0);
  }

  private void token(HttpExchange exchange) throws IOException {
    String query = exchange.getRequestMethod().equals("POST")
        ? new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
        : exchange.getRequestURI().getRawQuery();
    Map<String, List<String>> parameters = parameters(query);
    boolean allowed;
    if (exchange.getRequestMethod().equals("POST")) {
      allowed = List.of("refresh_token").equals(parameters.get("grant_type"))
          && List.of(REFRESH_TOKEN).equals(parameters.get("refresh_token"));
    } else {
      String expected = "Basic " + Base64.getEncoder().encodeToString((USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
      allowed = expected.equals(exchange.getRequestHeaders().getFirst("Authorization"));
    }
    if (!allowed) {
      send(exchange, 401, "{\"errors\":[{\"code\":\"UNAUTHORIZED\"}]}");
      return;
    }
    String token = UUID.randomUUID().toString();
    tokens.put(token, Set.copyOf(parameters.getOrDefault("scope", List.of())));
    String field = exchange.getRequestMethod().equals("POST") ? "access_token" : "token";
    send(exchange, 200, "{\"" + field + "\":\"" + token + "\"}");
  }

  private void storage(HttpExchange exchange) throws IOException {
    requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
    if (exchange.getRequestHeaders().containsKey("Authorization")) {
      send(exchange, 400, "Only one auth mechanism allowed");
      return;
    }
    String[] parts = exchange.getRequestURI().getPath().substring("/storage/".length()).split("/blobs/");
    byte[] blob = blobs.getOrDefault(parts[0], Map.of()).get(parts[1]);
    if (blob == null) {
      send(exchange, 404, "");
      return;
    }
    exchange.sendResponseHeaders(200, blob.length);
    exchange.getResponseBody().write(blob);
    exchange.close();
  }

  private void registry(HttpExchange exchange) throws IOException {
    String method = exchange.getRequestMethod();
    String path = exchange.getRequestURI().getPath().substring("/v2/".length());
    requests.add(method + " /v2/" + path + (exchange.getRequestURI().getRawQuery() != null ? "?" + exchange.getRequestURI().getRawQuery() : ""));
    byte[] body = exchange.getRequestBody().readAllBytes();
    int marker = Math.max(path.lastIndexOf("/blobs/"), path.lastIndexOf("/manifests/"));
    String repository = marker >= 0 ? path.substring(0, marker) : path;
    boolean write = !method.equals("GET") && !method.equals("HEAD");
    if (!authorized(exchange, repository, write)) {
      String scope = "repository:" + repository + ":" + (write ? "pull,push" : "pull");
      exchange.getResponseHeaders().add("WWW-Authenticate", "Bearer realm=\"http://" + host() + "/token\",service=\"fake\",scope=\"" + scope + "\"");
      send(exchange, 401, "{\"errors\":[{\"code\":\"UNAUTHORIZED\"}]}");
      return;
    }
    Map<String, String> query = new HashMap<>();
    parameters(exchange.getRequestURI().getRawQuery()).forEach((k, v) -> query.put(k, v.getFirst()));
    String rest = path.substring(marker);
    if (rest.startsWith("/blobs/uploads/") && method.equals("POST")) {
      String mount = query.get("mount");
      if (mount != null) {
        byte[] blob = blobs.getOrDefault(query.get("from"), Map.of()).get(mount);
        if (blob != null && scopes(exchange).contains("repository:" + query.get("from") + ":pull")) {
          blobs.computeIfAbsent(repository, r -> new ConcurrentHashMap<>()).put(mount, blob);
          mounts.incrementAndGet();
          send(exchange, 201, "");
          return;
        }
      }
      String id = UUID.randomUUID().toString();
      uploads.put(id, repository);
      exchange.getResponseHeaders().add("Location", "/v2/" + repository + "/blobs/uploads/" + id + "?state=x");
      send(exchange, 202, "");
    } else if (rest.startsWith("/blobs/uploads/") && method.equals("PUT")) {
      String id = rest.substring("/blobs/uploads/".length());
      String digest = query.get("digest");
      if (!repository.equals(uploads.remove(id)) || !"x".equals(query.get("state"))) {
        send(exchange, 404, "{\"errors\":[{\"code\":\"BLOB_UPLOAD_UNKNOWN\"}]}");
      } else if (!Digests.sha256(body).equals(digest)) {
        send(exchange, 400, "{\"errors\":[{\"code\":\"DIGEST_INVALID\"}]}");
      } else {
        blobs.computeIfAbsent(repository, r -> new ConcurrentHashMap<>()).put(digest, body);
        uploadsDone.incrementAndGet();
        send(exchange, 201, "");
      }
    } else if (rest.startsWith("/blobs/")) {
      String digest = rest.substring("/blobs/".length());
      byte[] blob = blobs.getOrDefault(repository, Map.of()).get(digest);
      if (blob == null) {
        send(exchange, 404, "");
      } else if (method.equals("HEAD")) {
        exchange.getResponseHeaders().add("Content-Length", String.valueOf(blob.length));
        exchange.sendResponseHeaders(200, -1);
        exchange.close();
      } else {
        exchange.getResponseHeaders().add("Location", "http://" + host() + "/storage/" + repository + "/blobs/" + digest);
        send(exchange, 307, "");
      }
    } else if (rest.startsWith("/manifests/") && method.equals("PUT")) {
      if (manifestDenials.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
        send(exchange, 403, "{\"errors\":[{\"code\":\"DENIED\",\"message\":\"permission_denied\"}]}");
        return;
      }
      String reference = rest.substring("/manifests/".length());
      String digest = Digests.sha256(body);
      if (reference.startsWith("sha256:") && !reference.equals(digest)) {
        send(exchange, 400, "{\"errors\":[{\"code\":\"DIGEST_INVALID\"}]}");
        return;
      }
      Map<String, Object> manifest = Json.parseObject(new String(body, StandardCharsets.UTF_8));
      Map<String, byte[]> repositoryBlobs = blobs.getOrDefault(repository, Map.of());
      Map<String, byte[]> repositoryManifests = manifests.computeIfAbsent(repository, r -> new ConcurrentHashMap<>());
      for (Object layer : Json.list(manifest.get("layers"), "layers")) {
        if (!repositoryBlobs.containsKey(Json.string(Json.object(layer, "layer"), "digest"))) {
          send(exchange, 400, "{\"errors\":[{\"code\":\"BLOB_UNKNOWN\"}]}");
          return;
        }
      }
      for (Object child : Json.list(manifest.get("manifests"), "manifests")) {
        if (!repositoryManifests.containsKey(Json.string(Json.object(child, "manifest"), "digest"))) {
          send(exchange, 400, "{\"errors\":[{\"code\":\"MANIFEST_UNKNOWN\"}]}");
          return;
        }
      }
      repositoryManifests.put(reference, body);
      repositoryManifests.put(digest, body);
      manifestTypes.put(digest, exchange.getRequestHeaders().getFirst("Content-Type"));
      exchange.getResponseHeaders().add("Docker-Content-Digest", digest);
      send(exchange, 201, "");
    } else if (rest.startsWith("/manifests/") && method.equals("GET")) {
      byte[] manifest = manifests.getOrDefault(repository, Map.of()).get(rest.substring("/manifests/".length()));
      if (manifest == null) {
        send(exchange, 404, "{\"errors\":[{\"code\":\"MANIFEST_UNKNOWN\"}]}");
        return;
      }
      exchange.getResponseHeaders().add("Content-Type", manifestTypes.get(Digests.sha256(manifest)));
      exchange.getResponseHeaders().add("Docker-Content-Digest", Digests.sha256(manifest));
      exchange.sendResponseHeaders(200, manifest.length);
      exchange.getResponseBody().write(manifest);
      exchange.close();
    } else {
      send(exchange, 404, "");
    }
  }

  private boolean authorized(HttpExchange exchange, String repository, boolean write) {
    Set<String> scopes = scopes(exchange);
    return scopes.contains("repository:" + repository + ":pull,push")
        || (!write && scopes.contains("repository:" + repository + ":pull"));
  }

  private Set<String> scopes(HttpExchange exchange) {
    String authorization = exchange.getRequestHeaders().getFirst("Authorization");
    if (authorization == null || !authorization.startsWith("Bearer ")) {
      return Set.of();
    }
    return tokens.getOrDefault(authorization.substring("Bearer ".length()), Set.of());
  }

  private static Map<String, List<String>> parameters(String query) {
    Map<String, List<String>> parameters = new HashMap<>();
    if (query == null || query.isEmpty()) {
      return parameters;
    }
    for (String pair : query.split("&")) {
      int equals = pair.indexOf('=');
      String name = URLDecoder.decode(equals < 0 ? pair : pair.substring(0, equals), StandardCharsets.UTF_8);
      String value = equals < 0 ? "" : URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8);
      parameters.computeIfAbsent(name, n -> new ArrayList<>()).add(value);
    }
    return parameters;
  }

  private static void send(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
    if (bytes.length > 0) {
      exchange.getResponseBody().write(bytes);
    }
    exchange.close();
  }
}
