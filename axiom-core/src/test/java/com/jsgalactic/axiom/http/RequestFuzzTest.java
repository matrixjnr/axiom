package com.jsgalactic.axiom.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import com.jsgalactic.axiom.routing.Route;
import java.util.Map;

/**
 * Fuzzes the raw request-path and query parser. A fuzzed input may be rejected with {@link
 * IllegalArgumentException} (including {@link InvalidRequestPathException}), but no other failure
 * may escape validation or the accessors. Regression mode replays the committed seed corpus.
 */
class RequestFuzzTest {
  @FuzzTest(maxDuration = "30s")
  void fuzzRawPaths(FuzzedDataProvider data) {
    var method = data.consumeString(16);
    var path = data.consumeString(128);
    var query = data.consumeString(128);
    var name = data.consumeString(32);
    var target = data.consumeRemainingAsString();

    check(method, path, query, name);
    // fromTarget splits the same fuzzed text into a path and query before validating it.
    checkTarget(method, target, name);
  }

  private static void check(String method, String path, String query, String name) {
    try {
      var request = new Request(method, path, query, Map.of(), Body.empty());
      assertThat(request.path()).isEqualTo(path);
      assertThat(request.query(name)).isNotNull();
      assertThat(new Route(method, path).path()).isEqualTo(path);
      assertThat(Request.get(path).path()).isEqualTo(path);
    } catch (IllegalArgumentException rejected) {
      // Invalid method, path, query or route template; all are documented rejections.
    } catch (Throwable unexpected) {
      throw new AssertionError("Unexpected failure while parsing a raw request path", unexpected);
    }
  }

  private static void checkTarget(String method, String target, String name) {
    try {
      var request = Request.fromTarget(method, target);
      assertThat(request.path()).isNotNull();
      assertThat(request.query(name)).isNotNull();
    } catch (IllegalArgumentException rejected) {
      // Invalid request target; the documented rejection path.
    } catch (Throwable unexpected) {
      throw new AssertionError("Unexpected failure while splitting a request target", unexpected);
    }
  }
}
