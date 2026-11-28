package com.jsgalactic.axiom.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.jsgalactic.axiom.Axiom;
import com.jsgalactic.axiom.error.BadRequestException;
import com.jsgalactic.axiom.http.Response;
import com.jsgalactic.axiom.observability.Health;
import com.jsgalactic.axiom.routing.Route;
import com.jsgalactic.axiom.test.TestClient;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Tests against a real H2 driver and HikariCP pool: latches and bounded waits, never a sleep. */
@Timeout(30)
class JdbcTest {
  private static String text(Response response) {
    Object body = response.body();
    return body instanceof byte[] bytes
        ? new String(bytes, StandardCharsets.UTF_8)
        : String.valueOf(body);
  }

  private static CompletableFuture<Response> get(TestClient client, String path) {
    var result = new CompletableFuture<Response>();
    Thread.ofVirtual()
        .start(() -> {
          try {
            result.complete(client.get(path));
          } catch (Throwable failure) {
            result.completeExceptionally(failure);
          }
        });
    return result;
  }

  private static boolean await(CountDownLatch latch) {
    try {
      return latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  private static Response done(CompletableFuture<Response> request) {
    try {
      return request.get(5, TimeUnit.SECONDS);
    } catch (Exception failure) {
      throw new AssertionError(failure);
    }
  }

  @Test
  void permitsAreReleasedAfterResponsesAndCountedOnBoundedSeries() throws Exception {
    var app = Axiom.create();
    var pool = RealPool.create(2);
    var metrics = new RecordingMetrics();
    app.metrics(metrics);
    app.get("/ok", ctx -> "ok");
    Jdbc.builder(app, pool).maxConnections(1).wait(Duration.ZERO).build().register();

    try (var client = TestClient.start(app)) {
      assertThat(client.get("/ok").status()).isEqualTo(200);
      assertThat(client.get("/ok").status()).isEqualTo(200);
    }

    assertThat(metrics.count(JdbcMetrics.GATE_ACQUIRED, "method", "GET", "route", "/ok"))
        .isEqualTo(2);
    assertThat(metrics.count(JdbcMetrics.GATE_RELEASED, "method", "GET", "route", "/ok"))
        .isEqualTo(2);
    assertThat(
            metrics.count(
                JdbcMetrics.ADMISSION_REJECTED,
                "method",
                "GET",
                "route",
                "/ok",
                "reason",
                JdbcMetrics.REASON))
        .isZero();
    assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
    pool.close();
  }

  @Test
  void fullGateAnswers503BeforeTheHandlerRunsThenAcceptsAgain() throws Exception {
    var app = Axiom.create();
    var entered = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var calls = new AtomicInteger();
    app.get(
        "/work",
        ctx -> {
          calls.incrementAndGet();
          entered.countDown();
          if (!await(resume)) {
            throw new IllegalStateException("handler was not resumed");
          }
          return "done";
        });
    var metrics = new RecordingMetrics();
    app.metrics(metrics);
    Jdbc.builder(app, RealPool.create(2)).maxConnections(1).wait(Duration.ZERO).build().register();

    try (var client = TestClient.start(app)) {
      var first = get(client, "/work");
      assertThat(await(entered)).isTrue();
      var rejected = client.get("/work");
      assertThat(rejected.status()).isEqualTo(503);
      assertThat(text(rejected)).contains("\"code\":\"db_capacity\"");
      assertThat(calls.get()).isEqualTo(1);
      resume.countDown();
      assertThat(done(first).status()).isEqualTo(200);
      assertThat(client.get("/work").status()).isEqualTo(200);
      assertThat(calls.get()).isEqualTo(2);
    }

    assertThat(
            metrics.count(
                JdbcMetrics.ADMISSION_REJECTED,
                "method",
                "GET",
                "route",
                "/work",
                "reason",
                JdbcMetrics.REASON))
        .isEqualTo(1);
  }

  @Test
  void perRouteCapRefusesOnlyTheCappedRoute() throws Exception {
    var app = Axiom.create();
    var entered = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    Route orders =
        app.get(
            "/orders",
            ctx -> {
              entered.countDown();
              if (!await(resume)) {
                throw new IllegalStateException("handler was not resumed");
              }
              return "order";
            });
    app.get("/other", ctx -> "other");
    Jdbc.builder(app, RealPool.create(4))
        .maxConnections(4)
        .routeLimit(orders, 1)
        .wait(Duration.ZERO)
        .build()
        .register();

    try (var client = TestClient.start(app)) {
      var first = get(client, "/orders");
      assertThat(await(entered)).isTrue();
      assertThat(client.get("/orders").status()).isEqualTo(503);
      assertThat(client.get("/other").status()).isEqualTo(200);
      resume.countDown();
      assertThat(done(first).status()).isEqualTo(200);
      assertThat(client.get("/orders").status()).isEqualTo(200);
    }
  }

  @Test
  void waitingRequestReceivesThePermitAfterRelease() throws Exception {
    var app = Axiom.create();
    var entered = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    app.get(
        "/work",
        ctx -> {
          entered.countDown();
          if (!await(resume)) {
            throw new IllegalStateException("handler was not resumed");
          }
          return "done";
        });
    Jdbc.builder(app, RealPool.create(2)).maxConnections(1).build().register();

    try (var client = TestClient.start(app)) {
      var first = get(client, "/work");
      assertThat(await(entered)).isTrue();
      var second = get(client, "/work");
      assertThat(second).isNotDone();
      resume.countDown();
      assertThat(done(first).status()).isEqualTo(200);
      assertThat(done(second).status()).isEqualTo(200);
    }
  }

  @Test
  void mappedAndUnmappedFailuresReleaseTheirPermits() throws Exception {
    var app = Axiom.create();
    app.get(
        "/bad",
        ctx -> {
          throw new BadRequestException("bad_request");
        });
    app.get(
        "/boom",
        ctx -> {
          throw new IllegalStateException("boom");
        });
    Jdbc.builder(app, RealPool.create(2)).maxConnections(1).wait(Duration.ZERO).build().register();

    try (var client = TestClient.startMappingFailures(app)) {
      assertThat(client.get("/bad").status()).isEqualTo(400);
      assertThat(client.get("/bad").status()).isEqualTo(400);
      assertThat(client.get("/boom").status()).isEqualTo(500);
      assertThat(client.get("/boom").status()).isEqualTo(500);
    }
  }

  @Test
  void wrapperExecutesRealSqlAndCountsEachFirstCloseOnce() throws Exception {
    var pool = RealPool.create(3);
    RealPool.createOrders(pool);
    var metrics = new RecordingMetrics();
    var options =
        new JdbcOptions(
            "orders", 4, Duration.ZERO, "SELECT 1", Duration.ofSeconds(1), Map.of(), true);
    var clock = new AtomicLong();
    var wrapper = new JdbcDataSource(pool, options, metrics, clock::getAndIncrement);

    Connection first = wrapper.getConnection();
    Connection second = wrapper.getConnection();
    try (PreparedStatement insert =
        first.prepareStatement("INSERT INTO orders (id, note) VALUES (?, ?)")) {
      insert.setLong(1, 7L);
      insert.setString(2, "real sql");
      assertThat(insert.executeUpdate()).isEqualTo(1);
    }
    assertThat(RealPool.countOrders(pool)).isEqualTo(1);
    assertThat(metrics.count(JdbcMetrics.CONNECTIONS_ACQUIRED, "name", "orders")).isEqualTo(2);
    assertThat(metrics.count(JdbcMetrics.CONNECTIONS_WAITED, "name", "orders")).isEqualTo(1);
    assertThat(metrics.count(JdbcMetrics.CONNECTIONS_RELEASED, "name", "orders")).isZero();
    assertThat(second.isClosed()).isFalse();

    first.close();
    first.close();
    second.close();
    assertThat(first.isClosed()).isTrue();
    assertThat(second.isClosed()).isTrue();
    assertThat(metrics.count(JdbcMetrics.CONNECTIONS_RELEASED, "name", "orders")).isEqualTo(2);
    assertThat(metrics.count(JdbcMetrics.CONNECTIONS_WAIT, "name", "orders")).isPositive();
    assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
    assertThat(wrapper.isWrapperFor(DataSource.class)).isTrue();
    assertThat(wrapper.unwrap(DataSource.class)).isSameAs(wrapper);
    assertThat(wrapper.getLoginTimeout()).isEqualTo(pool.getLoginTimeout());
    pool.close();
  }

  @Test
  void healthCheckUsesTheRealDriverAndHidesSqlFromItsReport() throws Exception {
    var pool = RealPool.create(2);
    var app = Axiom.create();
    var jdbc = Jdbc.builder(app, pool).build();
    var health = Health.builder(app).readiness("database", jdbc.healthCheck()).build();
    app.start();
    try {
      assertThat(health.readiness().status()).isEqualTo(Health.Status.UP);
      assertThat(health.readiness().checks()).containsEntry("database", Health.Status.UP);
    } finally {
      app.close();
    }

    var failing = RealPool.create(2);
    var failingApp = Axiom.create();
    var failingJdbc =
        Jdbc.builder(failingApp, failing)
            .probeQuery("SELECT secret_column FROM secret_table")
            .build();
    var failingHealth =
        Health.builder(failingApp).readiness("database", failingJdbc.healthCheck()).build();
    failingApp.start();
    try {
      var failingReport = failingHealth.readiness();
      assertThat(failingReport.status()).isEqualTo(Health.Status.DOWN);
      assertThat(failingReport.toJson())
          .doesNotContain("secret_column", "secret_table", "password", "SELECT");
    } finally {
      failingApp.close();
    }
    pool.close();
    failing.close();
  }

  @Test
  void connectionCleanupIsOptInAndNeverClosesTheApplicationPool() throws Exception {
    var app = Axiom.create();
    var pool = RealPool.create(2);
    var jdbc = Jdbc.builder(app, pool).build();
    app.start();
    Connection leftOpen = jdbc.dataSource().getConnection();
    app.close();
    assertThat(leftOpen.isClosed()).isFalse();
    assertThat(pool.isRunning()).isTrue();
    assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
    leftOpen.close();
    pool.close();

    var ownedApp = Axiom.create();
    var ownedPool = RealPool.create(2);
    var owned = Jdbc.builder(ownedApp, ownedPool).closeConnectionsOnShutdown().build();
    ownedApp.start();
    Connection tracked = owned.dataSource().getConnection();
    ownedApp.close();
    assertThat(tracked.isClosed()).isTrue();
    assertThat(ownedPool.isRunning()).isTrue();
    assertThat(ownedPool.getHikariPoolMXBean().getActiveConnections()).isZero();
    owned.close();
    assertThat(ownedPool.getHikariPoolMXBean().getActiveConnections()).isZero();
    ownedPool.close();
  }

  @Test
  void boundsAreValidatedWhenBuilt() {
    var app = Axiom.create();
    var pool = RealPool.create(1);
    assertThatIllegalArgumentException()
        .isThrownBy(() -> Jdbc.builder(app, pool).name("Bad Name").build());
    assertThatIllegalArgumentException()
        .isThrownBy(() -> Jdbc.builder(app, pool).maxConnections(0).build());
    assertThatIllegalArgumentException()
        .isThrownBy(() -> Jdbc.builder(app, pool).wait(Duration.ofMinutes(1)).build());
    assertThatIllegalArgumentException()
        .isThrownBy(() -> Jdbc.builder(app, pool).probeQuery("SELECT 1; DROP TABLE t").build());
    assertThatIllegalArgumentException()
        .isThrownBy(() ->
            Jdbc.builder(app, pool)
                .maxConnections(2)
                .routeLimit(new Route("GET", "/x"), 3)
                .build());
    app.close();
    pool.close();
  }

  @Test
  void checkedOutConnectionIsReturnedToThePoolOnClose() throws SQLException {
    var pool = RealPool.create(1);
    var app = Axiom.create();
    var jdbc = Jdbc.builder(app, pool).build();
    try (Connection connection = jdbc.dataSource().getConnection();
        Statement statement = connection.createStatement()) {
      assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
      try (var result = statement.executeQuery("SELECT 1")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getInt(1)).isEqualTo(1);
      }
    }
    assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
    assertThat(pool.getHikariPoolMXBean().getIdleConnections()).isEqualTo(1);
    app.close();
    pool.close();
  }
}
