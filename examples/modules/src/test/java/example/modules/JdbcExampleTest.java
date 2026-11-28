package example.modules;

import static org.assertj.core.api.Assertions.assertThat;

import com.jsgalactic.axiom.http.Response;
import com.jsgalactic.axiom.test.TestClient;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class JdbcExampleTest {
  private static String text(Response response) {
    return response.body() instanceof String value
        ? value
        : new String((byte[]) response.body(), StandardCharsets.UTF_8);
  }

  @Test
  void servesRealSqlUntilTheOnlyPermitIsHeld() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var ids = new AtomicInteger();
    HikariDataSource pool = Providers.jdbc("jdbc-example-test");
    var app =
        JdbcExample.create(
            pool,
            ctx -> {
              entered.countDown();
              if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("handler was not resumed");
              }
              try (Connection connection = pool.getConnection();
                  PreparedStatement insert =
                      connection.prepareStatement(
                          "INSERT INTO jdbc_events (id, note) VALUES (?, ?)")) {
                insert.setLong(1, ids.incrementAndGet());
                insert.setString(2, "from example");
                insert.executeUpdate();
              }
              return ctx.text("held");
            });

    try (var client = TestClient.start(app)) {
      var held =
          CompletableFuture.supplyAsync(() -> {
            try {
              return client.get("/orders");
            } catch (Exception failure) {
              throw new IllegalStateException(failure);
            }
          });
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      var refused = client.get("/orders");
      assertThat(refused.status()).isEqualTo(503);
      assertThat(refused.headers()).containsEntry("Content-Type", "application/problem+json");
      assertThat(text(refused)).contains("\"code\":\"db_capacity\"");
      release.countDown();
      assertThat(held.get(5, TimeUnit.SECONDS).status()).isEqualTo(200);
      assertThat(Providers.jdbcEvents(pool)).isEqualTo(1);
      assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();

      // The application owns the pool: closing the application leaves it open.
      app.close();
      assertThat(pool.isRunning()).isTrue();
    } finally {
      release.countDown();
      pool.close();
    }
  }
}
