package com.jsgalactic.axiom.benchmark.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jsgalactic.axiom.http.Request;
import com.jsgalactic.axiom.http.Response;
import com.jsgalactic.axiom.test.TestClient;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WorkloadTest {
  @Test
  void bothVariantsMatchThePinnedBodyAndHeaders() throws Exception {
    for (Variant variant : Variant.values()) {
      try (var client = TestClient.start(variant.createApplication())) {
        Response response = client.get(variant.path());

        assertThat(response.status()).isEqualTo(200);
        assertThat(bodyBytes(response.body())).isEqualTo(variant.bodyBytes());
        assertThat(header(response, "Content-Type")).isEqualTo(variant.contentType());
        assertThat(header(response, Variant.VARIANT_HEADER)).isEqualTo(variant.id());
      }
    }
  }

  @Test
  void headReturnsTheSameLengthWithoutABody() throws Exception {
    for (Variant variant : Variant.values()) {
      try (var client = TestClient.start(variant.createApplication())) {
        Response response = client.execute(Request.fromTarget("HEAD", variant.path()));

        assertThat(response.status()).isEqualTo(200);
        assertThat(bodyBytes(response.body())).isEmpty();
        assertThat(header(response, "Content-Length"))
            .isEqualTo(Integer.toString(variant.bodyBytes().length));
      }
    }
  }

  @Test
  void unacceptableAcceptIsNegotiatedOnlyForTheEncodedVariant() throws Exception {
    for (Variant variant : Variant.values()) {
      try (var client = TestClient.start(variant.createApplication())) {
        Response response =
            client.execute(
                Request.get(variant.path()).withHeaders(Map.of("Accept", "application/xml")));

        assertThat(response.status()).isEqualTo(variant == Variant.JSON ? 406 : 200);
      }
    }
  }

  @Test
  void malformedPathIsRejectedBeforeRouting() {
    assertThatThrownBy(() -> Request.fromTarget("GET", "/bad%2fpath"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static byte[] bodyBytes(Object body) {
    if (body == null) {
      return new byte[0];
    }
    if (body instanceof byte[] bytes) {
      return bytes;
    }
    return body.toString().getBytes(StandardCharsets.UTF_8);
  }

  private static String header(Response response, String name) {
    for (var entry : response.headers().entrySet()) {
      if (entry.getKey().equalsIgnoreCase(name)) {
        return entry.getValue();
      }
    }
    return null;
  }
}
