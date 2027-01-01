package com.github.thxmasj.backend.publish;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The parsing of JSON, of image references and of Docker's config.json. */
class ParsingTest {

  private static final String DIGEST = "sha256:" + "ab".repeat(32);

  @Test
  void readsJson() {
    Object value = Json.parse(" {\"a\": [1, -2.5, true, false, null], \"b\": \"x\\\"\\u00e9\\n\", \"c\": {}} ");

    Map<String, Object> object = Json.object(value, "value");
    assertEquals(List.of(1L, new java.math.BigDecimal("-2.5"), true, false), object.get("a") instanceof List<?> l ? l.subList(0, 4) : null);
    assertNull(((List<?>) object.get("a")).get(4));
    assertEquals("x\"é\n", object.get("b"));
    assertEquals(Map.of(), object.get("c"));
    assertEquals("\"x\\\"é\\n\"", Json.quote("x\"é\n"));
  }

  @Test
  void refusesBrokenJson() {
    assertThrows(IllegalArgumentException.class, () -> Json.parse("{\"a\": }"));
    assertThrows(IllegalArgumentException.class, () -> Json.parse("{\"a\": 1} x"));
    assertThrows(IllegalArgumentException.class, () -> Json.parse("[1, 2"));
    assertThrows(IllegalArgumentException.class, () -> Json.parseObject("[]"));
  }

  @Test
  void readsImageReferences() {
    assertEquals(new ImageReference("ghcr.io", "the-backend-project/kibitzer-api", "0.3.0", null),
        ImageReference.parse("ghcr.io/the-backend-project/kibitzer-api:0.3.0"));
    assertEquals(new ImageReference("localhost:5000", "a/b", null, DIGEST),
        ImageReference.parse("localhost:5000/a/b@" + DIGEST));
    ImageReference both = ImageReference.parse("myacr.azurecr.io/x:1@" + DIGEST);
    assertEquals("1", both.tagOrDigest());
    assertEquals("myacr.azurecr.io/x@" + DIGEST, both.pinned(DIGEST));
    assertEquals("myacr.azurecr.io/x:1@" + DIGEST, both.toString());
  }

  @Test
  void refusesImageReferencesWithoutRegistryTagOrDigest() {
    assertThrows(IllegalArgumentException.class, () -> ImageReference.parse("the-backend-project/kibitzer-api:0.3.0"));
    assertThrows(IllegalArgumentException.class, () -> ImageReference.parse("ghcr.io/the-backend-project/kibitzer-api"));
    assertThrows(IllegalArgumentException.class, () -> ImageReference.parse("ghcr.io/Upper/case:1"));
    assertThrows(IllegalArgumentException.class, () -> ImageReference.parse("ghcr.io/a@sha256:short"));
  }

  @Test
  void readsTheLoginsOfDocker() {
    RegistryCredentials credentials = RegistryCredentials.parse("""
        {
          "auths": {
            "ghcr.io": {"auth": "dXNlcjpwYXNz"},
            "https://index.docker.io/v1/": {"auth": "aHViOnRva2Vu"},
            "myacr.azurecr.io": {"auth": "MDAwMDAwMDAtMDAwMC0wMDAwLTAwMDAtMDAwMDAwMDAwMDAwOg==", "identitytoken": "refresh"},
            "empty.example.com": {}
          },
          "credsStore": "desktop"
        }
        """);

    assertEquals(new RegistryCredentials.Login("user", "pass", null), credentials.login("ghcr.io").orElseThrow());
    assertEquals(new RegistryCredentials.Login("hub", "token", null), credentials.login("index.docker.io").orElseThrow());
    assertEquals("refresh", credentials.login("myacr.azurecr.io").orElseThrow().identityToken());
    assertTrue(credentials.login("empty.example.com").isEmpty());
    assertTrue(credentials.login("other.example.com").isEmpty());
    assertEquals("Login[user]", credentials.login("ghcr.io").orElseThrow().toString());
  }

  @Test
  void speaksPlainHttpToARegistryOnLocalhostOnly() {
    assertEquals("http://localhost:5000", RegistryClient.baseUri("localhost:5000"));
    assertEquals("http://127.0.0.1:5000", RegistryClient.baseUri("127.0.0.1:5000"));
    assertEquals("http://[::1]:5000", RegistryClient.baseUri("[::1]:5000"));
    assertEquals("https://ghcr.io", RegistryClient.baseUri("ghcr.io"));
    assertEquals("https://registry.example.com:8443", RegistryClient.baseUri("registry.example.com:8443"));
  }
}
