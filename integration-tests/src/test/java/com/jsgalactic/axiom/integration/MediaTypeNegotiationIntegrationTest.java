package com.jsgalactic.axiom.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.jsgalactic.axiom.Axiom;
import com.jsgalactic.axiom.http.Body;
import com.jsgalactic.axiom.http.Request;
import com.jsgalactic.axiom.http.Response;
import com.jsgalactic.axiom.routing.RouteDoc;
import com.jsgalactic.axiom.test.TestClient;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Per-route consumes and produces declarations are enforced by the shared dispatch path. */
class MediaTypeNegotiationIntegrationTest {
  @Test
  void enforcesDeclaredRequestAndResponseMediaTypes() throws Exception {
    var app = Axiom.create();
    var route =
        app.post(
            "/items",
            ctx -> Response.of(201, "created").withHeader("Content-Type", "application/json"));
    app.describe(
        route,
        RouteDoc.summary("Create an item")
            .requestBody(String.class, "application/json")
            .response(201, "Created", String.class, "application/json"));

    try (var client = TestClient.start(app)) {
      assertThat(client.post("/items", "application/json", "{}").status()).isEqualTo(201);

      var wrongType = client.post("/items", "text/plain", "plain");
      assertThat(wrongType.status()).isEqualTo(415);
      assertThat(new String((byte[]) wrongType.body(), StandardCharsets.UTF_8))
          .contains("unsupported_media_type");

      var acceptable =
          client.execute(
              new Request(
                  "POST",
                  "/items",
                  Map.of("Accept", "application/json"),
                  Body.of("application/json", "{}".getBytes(StandardCharsets.UTF_8))));
      assertThat(acceptable.status()).isEqualTo(201);

      var unacceptable =
          client.execute(
              new Request(
                  "POST",
                  "/items",
                  Map.of("Accept", "text/plain"),
                  Body.of("application/json", "{}".getBytes(StandardCharsets.UTF_8))));
      assertThat(unacceptable.status()).isEqualTo(406);
      assertThat(new String((byte[]) unacceptable.body(), StandardCharsets.UTF_8))
          .contains("not_acceptable");
    }
  }

  @Test
  void routesWithoutMediaTypeDeclarationsKeepTheExistingBehavior() throws Exception {
    var app = Axiom.create();
    app.post("/open", ctx -> Response.of(200, "ok").withHeader("Content-Type", "text/plain"));
    try (var client = TestClient.start(app)) {
      assertThat(client.post("/open", "text/plain", "anything").status()).isEqualTo(200);
      var request =
          new Request(
              "POST",
              "/open",
              Map.of("Accept", "application/json"),
              Body.of("text/plain", "anything".getBytes(StandardCharsets.UTF_8)));
      assertThat(client.execute(request).status()).isEqualTo(200);
    }
  }
}
