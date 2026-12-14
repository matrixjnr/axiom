package com.jsgalactic.axiom.http.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jsgalactic.axiom.application.Application;
import com.jsgalactic.axiom.application.ManagementOptions;
import com.jsgalactic.axiom.error.UnauthorizedException;
import com.jsgalactic.axiom.observability.Health;
import com.jsgalactic.axiom.observability.Metrics;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Real-socket proof that the opt-in management listener is separate, bounded and application-owned.
 */
@Tag("integration")
class ManagementListenerTest {
  private static final String EXPOSITION =
      "# HELP demo_total Demo.\n# TYPE demo_total counter\ndemo_total 7\n";

  @Test
  void servesHealthAndMetricsButNoApplicationRoutesOrMiddleware() throws Exception {
    try (var fixture = new Fixture()) {
      var app = fixture.app;
      app.management(ManagementOptions.of(0)).metrics(new TextMetrics());
      // Built for the application, but deliberately not registered on its routes.
      Health.builder(app).build();
      app.use((context, next) -> next.run().withHeader("X-App-Middleware", "yes"));
      app.get("/app-only", context -> "application");
      var application = fixture.listen();
      var management = app.managementServer().orElseThrow();

      assertThat(management.localAddress().getAddress().isLoopbackAddress()).isTrue();
      try (var appWire = new Wire(application);
          var mgmtWire = new Wire(management)) {
        for (var path :
            new String[] {
              "/health/startup",
              "/health/live",
              "/health/liveness",
              "/health/ready",
              "/health/readiness"
            }) {
          var health = mgmtWire.get(path);
          assertThat(health.status()).as(path).isEqualTo(200);
          assertThat(health.text()).as(path).isEqualTo("{\"status\":\"UP\"}");
          assertThat(health.headers()).doesNotContainKey("x-app-middleware");
        }
        var scrape = mgmtWire.get("/metrics");
        assertThat(scrape.status()).isEqualTo(200);
        assertThat(scrape.text()).isEqualTo(EXPOSITION);
        assertThat(scrape.headers())
            .containsEntry("content-type", "text/plain; version=0.0.4; charset=utf-8");

        assertThat(mgmtWire.get("/app-only").status()).isEqualTo(404);
        // Diagnostics are not on the application port unless the application registers them.
        assertThat(appWire.get("/metrics").status()).isEqualTo(404);
        assertThat(appWire.get("/health/live").status()).isEqualTo(404);
        assertThat(appWire.get("/app-only").text()).isEqualTo("application");
        assertThat(appWire.get("/app-only").headers()).containsEntry("x-app-middleware", "yes");
      }
    }
  }

  @Test
  void closingOneListenerLeavesManagementAndClosingApplicationStopsBoth() throws Exception {
    try (var fixture = new Fixture()) {
      var app = fixture.app;
      app.management(ManagementOptions.of(0)).metrics(new TextMetrics());
      Health.builder(app).build();
      var first = fixture.listen();
      var second = fixture.listen();
      var management = app.managementServer().orElseThrow();

      first.close();
      first.termination().toCompletableFuture().get(10, TimeUnit.SECONDS);
      assertThat(first.isOpen()).isFalse();
      assertThat(second.isOpen()).isTrue();
      assertThat(management.isOpen()).isTrue();
      try (var wire = new Wire(management)) {
        assertThat(wire.get("/health/live").status()).isEqualTo(200);
      }

      app.close();
      management.termination().toCompletableFuture().get(10, TimeUnit.SECONDS);
      second.termination().toCompletableFuture().get(10, TimeUnit.SECONDS);
      assertThat(management.isOpen()).isFalse();
      assertThat(second.isOpen()).isFalse();
      assertThatThrownBy(() -> new Wire(management)).isInstanceOf(IOException.class);
      assertThat(app.state()).isEqualTo(Application.State.CLOSED);
    }
  }

  @Test
  void refusesWildcardBindUnlessExplicitlyAllowed() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.app.management(ManagementOptions.builder().host("0.0.0.0").port(0).build());
      assertThatThrownBy(fixture::listen)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("wildcard");
      // The bad address is rejected before start(), so nothing was bound or started.
      assertThat(fixture.app.state()).isEqualTo(Application.State.CONFIGURING);
      assertThat(fixture.app.managementServer()).isEmpty();
    }
    try (var fixture = new Fixture()) {
      fixture.app.management(
          ManagementOptions.builder().host("0.0.0.0").port(0).allowWildcardBind(true).build());
      fixture.listen();
      var management = fixture.app.managementServer().orElseThrow();
      assertThat(management.localAddress().getAddress().isAnyLocalAddress()).isTrue();
      try (var wire = new Wire(management)) {
        assertThat(wire.get("/metrics").status()).isEqualTo(200);
      }
    }
  }

  @Test
  void failedManagementBindLeavesNoOwnedListenerAndCanBeRetried() throws Exception {
    // Occupy the exact loopback address management binds: a wildcard socket can coexist with a
    // loopback bind on some operating systems and would not force the failed bind being tested.
    var occupied = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
    try (var fixture = new Fixture()) {
      var port = occupied.getLocalPort();
      fixture.app.management(ManagementOptions.of(port)).metrics(new TextMetrics());
      assertThatThrownBy(fixture::listen).isInstanceOf(IOException.class);
      assertThat(fixture.app.managementServer()).isEmpty();
      assertThat(fixture.app.state()).isEqualTo(Application.State.RUNNING);

      occupied.close();
      fixture.listen();
      var management = fixture.app.managementServer().orElseThrow();
      try (var wire = new Wire(management)) {
        assertThat(wire.get("/metrics").status()).isEqualTo(200);
      }
    } finally {
      occupied.close();
    }
  }

  @Test
  void metricsAccessGuardsOnlyTheScrape() throws Exception {
    try (var fixture = new Fixture()) {
      var app = fixture.app;
      app.management(
              ManagementOptions.builder()
                  .port(0)
                  .metricsAccess((ctx, next) -> {
                    if (!"ops".equals(ctx.request().header("X-Ops-Token").orElse(null))) {
                      throw new UnauthorizedException("Bearer realm=\"management\"");
                    }
                    return next.run();
                  })
                  .build())
          .metrics(new TextMetrics());
      Health.builder(app).build();
      fixture.listen();
      var management = app.managementServer().orElseThrow();
      try (var wire = new Wire(management)) {
        assertThat(wire.get("/metrics").status()).isEqualTo(401);
        // Probes stay open for orchestrators.
        assertThat(wire.get("/health/live").status()).isEqualTo(200);
        wire.write("GET /metrics HTTP/1.1\r\nHost: a\r\nX-Ops-Token: ops\r\n\r\n");
        var scrape = wire.read(false);
        assertThat(scrape.status()).isEqualTo(200);
        assertThat(scrape.text()).isEqualTo(EXPOSITION);
      }
    }
  }

  @Test
  void withoutManagementConfigThereIsOnlyOneListener() throws Exception {
    try (var fixture = new Fixture()) {
      var app = fixture.app;
      assertThat(app.management()).isEmpty();
      assertThat(app.managementServer()).isEmpty();
      app.get("/health/live", context -> "registered by the application");
      var server = fixture.listen();
      try (var wire = new Wire(server)) {
        assertThat(wire.get("/health/live").text()).isEqualTo("registered by the application");
      }
      assertThat(app.managementServer()).isEmpty();
    }
  }

  /** A metrics implementation whose exposition text comes from the application's Metrics SPI. */
  private static final class TextMetrics implements Metrics {
    @Override
    public Counter counter(String name, String... tags) {
      return Metrics.NOOP.counter(name, tags);
    }

    @Override
    public Gauge gauge(String name, String... tags) {
      return Metrics.NOOP.gauge(name, tags);
    }

    @Override
    public Timer timer(String name, String... tags) {
      return Metrics.NOOP.timer(name, tags);
    }

    @Override
    public Optional<String> prometheusText() {
      return Optional.of(EXPOSITION);
    }
  }
}
