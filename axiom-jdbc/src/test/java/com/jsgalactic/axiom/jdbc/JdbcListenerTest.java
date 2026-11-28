package com.jsgalactic.axiom.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import com.jsgalactic.axiom.Axiom;
import com.jsgalactic.axiom.lifecycle.Server;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The gate over a live listener with a real H2 database and HikariCP pool. */
@Tag("integration")
class JdbcListenerTest {
  private static HttpResponse<String> send(HttpClient client, Server server, String path)
      throws Exception {
    var address = server.localAddress();
    var uri =
        URI.create(
            "http://" + address.getAddress().getHostAddress() + ":" + address.getPort() + path);
    return client.send(
        HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void fullGateAnswers503WithoutCallingTheHandler() throws Exception {
    var app = Axiom.create();
    var entered = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var calls = new AtomicInteger();
    app.get(
        "/work",
        ctx -> {
          calls.incrementAndGet();
          entered.countDown();
          if (!resume.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("handler was not resumed");
          }
          return "done";
        });
    Jdbc.builder(app, RealPool.create(2)).maxConnections(1).wait(Duration.ZERO).build().register();

    try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
      var server = app.listen(0);
      try {
        var first = new CompletableFuture<Integer>();
        Thread.ofVirtual().start(() -> first.complete(sendQuietly(client, server, "/work")));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        var rejected = send(client, server, "/work");
        assertThat(rejected.statusCode()).isEqualTo(503);
        assertThat(rejected.headers().firstValue("Content-Type"))
            .contains("application/problem+json");
        assertThat(rejected.body()).contains("\"code\":\"db_capacity\"");
        assertThat(calls.get()).isEqualTo(1);

        resume.countDown();
        assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(200);
        assertThat(send(client, server, "/work").statusCode()).isEqualTo(200);
        assertThat(calls.get()).isEqualTo(2);
      } finally {
        server.close();
        server.termination().toCompletableFuture().get(10, TimeUnit.SECONDS);
      }
    } finally {
      app.close();
    }
  }

  @Test
  void realPoolExecutesSqlBoundedByTheGateAndLeavesNoConnectionCheckedOut() throws Exception {
    HikariDataSource pool = RealPool.create(2);
    RealPool.createOrders(pool);
    var app = Axiom.create();
    var entered = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var ids = new AtomicInteger();
    var jdbc = Jdbc.builder(app, pool).maxConnections(1).wait(Duration.ZERO).build().register();
    app.get(
        "/orders",
        ctx -> {
          entered.countDown();
          if (!resume.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("handler was not resumed");
          }
          try (Connection connection = jdbc.dataSource().getConnection();
              PreparedStatement insert =
                  connection.prepareStatement("INSERT INTO orders (id, note) VALUES (?, ?)")) {
            insert.setLong(1, ids.incrementAndGet());
            insert.setString(2, "from listener");
            insert.executeUpdate();
          }
          return ctx.text("inserted");
        });

    try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
      var server = app.listen(0);
      try {
        var first = new CompletableFuture<Integer>();
        Thread.ofVirtual().start(() -> first.complete(sendQuietly(client, server, "/orders")));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(send(client, server, "/orders").statusCode()).isEqualTo(503);
        assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();

        resume.countDown();
        assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(200);
        assertThat(send(client, server, "/orders").statusCode()).isEqualTo(200);
        assertThat(RealPool.countOrders(pool)).isEqualTo(2);
        assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();

        // The application owns the pool: closing it leaves the HikariDataSource running.
        app.close();
        assertThat(pool.isRunning()).isTrue();
      } finally {
        server.close();
        server.termination().toCompletableFuture().get(10, TimeUnit.SECONDS);
        pool.close();
      }
    } finally {
      app.close();
    }
  }

  private static int sendQuietly(HttpClient client, Server server, String path) {
    try {
      return send(client, server, path).statusCode();
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }
}
