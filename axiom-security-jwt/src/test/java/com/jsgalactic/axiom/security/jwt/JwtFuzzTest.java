package com.jsgalactic.axiom.security.jwt;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import com.jsgalactic.axiom.error.UnauthorizedException;
import com.jsgalactic.axiom.http.Body;
import com.jsgalactic.axiom.http.Request;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

/**
 * Fuzzes the strict JOSE JSON parser and Bearer-token authentication. Malformed input may be
 * rejected with {@link IllegalArgumentException} by the parser, or with a 401 {@code invalid_token}
 * by the authenticator; no other exception may escape, and no token text may appear in an exception
 * message.
 */
class JwtFuzzTest {
  private static final JwtAuthenticator AUTHENTICATOR =
      JwtAuthenticator.builder()
          .hmacKey(JwsAlgorithm.HS256, "0123456789abcdef0123456789abcdef".getBytes(US_ASCII))
          .issuer("https://issuer.test")
          .audience("notes")
          .clock(Clock.fixed(Instant.ofEpochSecond(1_791_028_800L), ZoneOffset.UTC))
          .build();

  @FuzzTest(maxDuration = "30s")
  void fuzzJwtParsers(FuzzedDataProvider data) {
    var jsonLength = data.consumeInt(0, 2048);
    var json = data.consumeBytes(jsonLength);
    var bearer = data.consumeBoolean();
    // Request headers may not contain controls; the fuzzer still controls every printable byte.
    var token = printable(data.consumeRemainingAsString());
    checkJson(json);
    checkBearer(token, bearer);
  }

  private static String printable(String text) {
    var result = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      result.append(c >= 33 && c <= 126 ? c : 'A');
    }
    return result.toString();
  }

  private static void checkJson(byte[] json) {
    try {
      assertThat(Json.parseObject(json)).isNotNull();
    } catch (IllegalArgumentException rejected) {
      // Malformed UTF-8, syntax, duplicate members or trailing content: documented rejections.
    } catch (Throwable unexpected) {
      throw new AssertionError("Unexpected failure while parsing JOSE JSON", unexpected);
    }
  }

  private static void checkBearer(String token, boolean bearer) {
    var scheme = bearer ? "Bearer " : "Basic ";
    var request =
        new Request("GET", "/", "", Map.of("Authorization", scheme + token), Body.empty());
    try {
      // An empty Optional means the header did not carry credentials for this authenticator.
      AUTHENTICATOR.authenticate(request);
    } catch (UnauthorizedException failure) {
      assertThat(failure.status()).isEqualTo(401);
      assertThat(failure.code()).isEqualTo("invalid_token");
      if (token.length() >= 8) {
        assertThat(failure.getMessage()).doesNotContain(token);
        if (failure.getCause() != null) {
          assertThat(failure.getCause().getMessage()).doesNotContain(token);
        }
      }
    } catch (Throwable unexpected) {
      throw new AssertionError(
          "Unexpected failure while authenticating a Bearer token", unexpected);
    }
  }
}
