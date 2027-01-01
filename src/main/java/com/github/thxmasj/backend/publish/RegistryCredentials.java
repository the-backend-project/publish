package com.github.thxmasj.backend.publish;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The credentials of the registries, from Docker's {@code config.json}, which {@code docker login} and
 * {@code az acr login} write, so that the workflow logs in as it would for Docker and the tool takes the logins from
 * there. It reads the entries of {@code auths}, not credential helpers, which a runner of GitHub Actions doesn't have.
 */
final class RegistryCredentials {

  /**
   * A login to a registry.
   *
   * @param username      the user name, or null with an identity token
   * @param password      the password or token, or null with an identity token
   * @param identityToken a refresh token that the registry's token endpoint exchanges, as {@code docker login} keeps
   *                      for a registry such as Azure Container Registry, or null
   */
  record Login(String username, String password, String identityToken) {

    @Override
    public String toString() {
      return "Login[" + username + "]";
    }
  }

  private final Map<String, Login> logins;

  private RegistryCredentials(Map<String, Login> logins) {
    this.logins = logins;
  }

  static RegistryCredentials none() {
    return new RegistryCredentials(Map.of());
  }

  /** The logins of {@code $DOCKER_CONFIG/config.json}, or of {@code ~/.docker/config.json}, none if it is missing. */
  static RegistryCredentials fromDockerConfig(Map<String, String> environment) {
    String directory = environment.get("DOCKER_CONFIG");
    Path file = directory != null && !directory.isEmpty()
        ? Path.of(directory, "config.json")
        : Path.of(System.getProperty("user.home"), ".docker", "config.json");
    if (!Files.exists(file)) {
      return none();
    }
    try {
      return parse(Files.readString(file));
    } catch (IOException e) {
      throw new UncheckedIOException("Reading " + file, e);
    }
  }

  static RegistryCredentials parse(String configJson) {
    Map<String, Object> config = Json.parseObject(configJson);
    Map<String, Login> logins = new HashMap<>();
    Object auths = config.get("auths");
    if (auths != null) {
      for (Map.Entry<String, Object> entry : Json.object(auths, "auths").entrySet()) {
        Map<String, Object> auth = Json.object(entry.getValue(), "auths." + entry.getKey());
        String username = Json.string(auth, "username");
        String password = Json.string(auth, "password");
        String encoded = Json.string(auth, "auth");
        if (encoded != null && !encoded.isEmpty()) {
          String decoded = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
          int colon = decoded.indexOf(':');
          if (colon >= 0) {
            username = decoded.substring(0, colon);
            password = decoded.substring(colon + 1);
          }
        }
        String identityToken = Json.string(auth, "identitytoken");
        if (identityToken != null && identityToken.isEmpty()) {
          identityToken = null;
        }
        if (password != null || identityToken != null) {
          logins.put(host(entry.getKey()), new Login(username, password, identityToken));
        }
      }
    }
    return new RegistryCredentials(logins);
  }

  Optional<Login> login(String registry) {
    return Optional.ofNullable(logins.get(registry));
  }

  /** The host of a key of {@code auths}, which may be a URL, such as {@code https://ghcr.io/v1/}. */
  private static String host(String key) {
    String host = key;
    int scheme = host.indexOf("://");
    if (scheme >= 0) {
      host = host.substring(scheme + 3);
    }
    int slash = host.indexOf('/');
    if (slash >= 0) {
      host = host.substring(0, slash);
    }
    return host;
  }
}
