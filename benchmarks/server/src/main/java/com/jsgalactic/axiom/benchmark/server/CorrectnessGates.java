package com.jsgalactic.axiom.benchmark.server;

import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Correctness checks that run before any timing observation.
 *
 * <p>Every gate compares an exact expected value. The first mismatch throws {@link GateFailure} and
 * carries the results collected so far, so a failed attempt is retained with its reason instead of
 * being silently discarded. The transport is an interface so the checks themselves can be tested
 * without opening a socket.
 */
final class CorrectnessGates {
  private static final String MALFORMED_PATH = "/bad%2fpath";
  private static final String UNACCEPTABLE_ACCEPT = "application/xml";

  private CorrectnessGates() {}

  /**
   * Runs the gates in their pinned order against a server.
   *
   * @param client transport used for the checks
   * @param variant variant whose contract is checked
   * @return one result per gate, all passing
   * @throws GateFailure on the first mismatch, with the results collected so far
   */
  static List<GateResult> run(GateClient client, Variant variant) {
    var results = new ArrayList<GateResult>();
    GateResponse response = exchange(results, "status", client, "GET", variant.path(), Map.of());
    check(results, "status", "200", Integer.toString(response.status()), response.status() == 200);

    byte[] expected = variant.bodyBytes();
    check(
        results,
        "bodyBytes",
        describe(expected),
        describe(response.body()),
        Arrays.equals(expected, response.body()));

    String expectedHeaders =
        "Content-Type="
            + variant.contentType()
            + ", "
            + Variant.VARIANT_HEADER
            + "="
            + variant.id();
    String actualHeaders =
        "Content-Type="
            + header(response, "Content-Type")
            + ", "
            + Variant.VARIANT_HEADER
            + "="
            + header(response, Variant.VARIANT_HEADER);
    check(
        results, "headers", expectedHeaders, actualHeaders, expectedHeaders.equals(actualHeaders));

    boolean reused;
    try {
      reused = client.keepAliveReuse(variant.path());
    } catch (Exception e) {
      throw new GateFailure("keepAliveReuse", "true", describe(e), List.copyOf(results));
    }
    check(results, "keepAliveReuse", "true", Boolean.toString(reused), reused);

    GateResponse head = exchange(results, "head", client, "HEAD", variant.path(), Map.of());
    String length = header(head, "Content-Length");
    boolean headOk =
        head.status() == 200
            && head.body().length == 0
            && (length == null || length.equals(Integer.toString(expected.length)));
    check(
        results,
        "head",
        "200, empty body, Content-Length=" + expected.length,
        head.status() + ", " + head.body().length + " body bytes, Content-Length=" + length,
        headOk);

    GateResponse malformed =
        exchange(results, "malformedPath", client, "GET", MALFORMED_PATH, Map.of());
    check(
        results,
        "malformedPath",
        "400",
        Integer.toString(malformed.status()),
        malformed.status() == 400);

    GateResponse unacceptable =
        exchange(
            results,
            "unacceptableAccept",
            client,
            "GET",
            variant.path(),
            Map.of("Accept", UNACCEPTABLE_ACCEPT));
    // Only responses with an installed codec are negotiated. The JSON variant has one and must
    // answer 406; the plain text response has none, so a well-formed Accept header is advisory.
    int expectedStatus = variant == Variant.JSON ? 406 : 200;
    check(
        results,
        "unacceptableAccept",
        Integer.toString(expectedStatus),
        Integer.toString(unacceptable.status()),
        unacceptable.status() == expectedStatus);

    return List.copyOf(results);
  }

  private static GateResponse exchange(
      List<GateResult> results,
      String name,
      GateClient client,
      String method,
      String target,
      Map<String, String> headers) {
    try {
      return client.exchange(method, target, headers);
    } catch (Exception e) {
      throw new GateFailure(name, "a response", describe(e), List.copyOf(results));
    }
  }

  private static void check(
      List<GateResult> results, String name, String expected, String actual, boolean passed) {
    results.add(new GateResult(name, passed, expected, actual));
    if (!passed) {
      throw new GateFailure(name, expected, actual, List.copyOf(results));
    }
  }

  private static String header(GateResponse response, String name) {
    for (var entry : response.headers().entrySet()) {
      if (entry.getKey().equalsIgnoreCase(name)) {
        return entry.getValue();
      }
    }
    return null;
  }

  private static String describe(byte[] body) {
    String text = new String(body, StandardCharsets.UTF_8);
    return body.length + " bytes " + Json.quote(text);
  }

  private static String describe(Exception e) {
    String message = e.getMessage() == null ? "" : ": " + e.getMessage().replace('\n', ' ');
    return e.getClass().getSimpleName() + message;
  }

  /** Minimal request/response view used by the gates. */
  interface GateClient {
    /**
     * Sends one request and returns its status, body bytes and response headers.
     *
     * @param method HTTP method
     * @param target absolute request target
     * @param headers request headers
     * @return the response
     * @throws Exception if the exchange fails
     */
    GateResponse exchange(String method, String target, Map<String, String> headers)
        throws Exception;

    /**
     * Sends two sequential requests on one connection and reports whether it was reused.
     *
     * @param target absolute request target
     * @return true when both responses arrived on the same socket
     * @throws Exception if the exchange fails
     */
    boolean keepAliveReuse(String target) throws Exception;
  }

  /** The exact response values a gate compares. */
  record GateResponse(int status, byte[] body, Map<String, String> headers) {}

  /** Outcome of one correctness gate. */
  record GateResult(String name, boolean passed, String expected, String actual) {}

  /** Thrown on the first mismatch so the run stops before any timing begins. */
  static final class GateFailure extends RuntimeException {
    @Serial private static final long serialVersionUID = 1L;

    private final transient List<GateResult> results;

    GateFailure(String gate, String expected, String actual, List<GateResult> results) {
      super("Correctness gate '" + gate + "' failed: expected " + expected + " but got " + actual);
      this.results = List.copyOf(results);
    }

    /**
     * Returns the gates that ran before and including the failed one.
     *
     * @return retained gate results
     */
    List<GateResult> results() {
      return results;
    }
  }
}
