package com.jsgalactic.axiom.benchmark.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jsgalactic.axiom.benchmark.server.CorrectnessGates.GateClient;
import com.jsgalactic.axiom.benchmark.server.CorrectnessGates.GateFailure;
import com.jsgalactic.axiom.benchmark.server.CorrectnessGates.GateResponse;
import com.jsgalactic.axiom.benchmark.server.CorrectnessGates.GateResult;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CorrectnessGatesTest {
  @Test
  void runsEveryGateInOrderForBothVariants() {
    for (Variant variant : Variant.values()) {
      var client = new FakeClient(variant);
      List<GateResult> results = CorrectnessGates.run(client, variant);

      assertThat(results)
          .extracting(GateResult::name)
          .containsExactly(
              "status",
              "bodyBytes",
              "headers",
              "keepAliveReuse",
              "head",
              "malformedPath",
              "unacceptableAccept");
      assertThat(results).allMatch(GateResult::passed);
      assertThat(client.calls).contains("GET " + variant.path(), "HEAD " + variant.path());
    }
  }

  @Test
  void failsAtWrongBodyBytesBeforeLaterGates() {
    var client = new FakeClient(Variant.JSON);
    client.responses.put(
        "GET /json/42",
        new GateResponse(200, "wrong".getBytes(StandardCharsets.UTF_8), client.headers));

    assertThatThrownBy(() -> CorrectnessGates.run(client, Variant.JSON))
        .isInstanceOf(GateFailure.class)
        .hasMessageContaining("bodyBytes")
        .satisfies(thrown -> assertThat(((GateFailure) thrown).results()).hasSize(2));

    assertThat(client.calls).doesNotContain("GET /bad%2fpath");
  }

  @Test
  void failsAtWrongStatusBeforeReadingTheBody() {
    var client = new FakeClient(Variant.PLAIN);
    client.responses.put("GET /plain", new GateResponse(500, new byte[0], client.headers));

    assertThatThrownBy(() -> CorrectnessGates.run(client, Variant.PLAIN))
        .isInstanceOf(GateFailure.class)
        .hasMessageContaining("status")
        .satisfies(thrown -> assertThat(((GateFailure) thrown).results()).hasSize(1));

    assertThat(client.calls).containsExactly("GET /plain");
  }

  @Test
  void failsWhenKeepAliveWasNotReused() {
    var client = new FakeClient(Variant.JSON);
    client.reuse = false;

    assertThatThrownBy(() -> CorrectnessGates.run(client, Variant.JSON))
        .isInstanceOf(GateFailure.class)
        .hasMessageContaining("keepAliveReuse")
        .satisfies(thrown -> assertThat(((GateFailure) thrown).results()).hasSize(4));

    assertThat(client.calls).doesNotContain("HEAD /json/42");
  }

  /** A deterministic gate transport that records every call. */
  static final class FakeClient implements GateClient {
    final Map<String, GateResponse> responses = new HashMap<>();
    final List<String> calls = new ArrayList<>();
    final Map<String, String> headers;
    boolean reuse = true;

    FakeClient(Variant variant) {
      headers = Map.of("Content-Type", variant.contentType(), Variant.VARIANT_HEADER, variant.id());
      responses.put("GET " + variant.path(), new GateResponse(200, variant.bodyBytes(), headers));
      responses.put(
          "HEAD " + variant.path(),
          new GateResponse(
              200,
              new byte[0],
              Map.of("Content-Length", Integer.toString(variant.bodyBytes().length))));
      responses.put("GET /bad%2fpath", new GateResponse(400, new byte[0], Map.of()));
      responses.put(
          "GET " + variant.path() + " Accept",
          new GateResponse(variant == Variant.JSON ? 406 : 200, new byte[0], Map.of()));
    }

    @Override
    public GateResponse exchange(String method, String target, Map<String, String> requestHeaders) {
      String key = method + " " + target + (requestHeaders.containsKey("Accept") ? " Accept" : "");
      calls.add(key);
      return responses.get(key);
    }

    @Override
    public boolean keepAliveReuse(String target) {
      calls.add("KEEP " + target);
      return reuse;
    }
  }
}
