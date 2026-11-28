package example.modules;

import com.jsgalactic.axiom.Axiom;
import com.jsgalactic.axiom.application.Application;
import com.jsgalactic.axiom.context.Handler;
import com.jsgalactic.axiom.jdbc.Jdbc;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

/**
 * Bounds database work to one request at a time with an application-owned {@link DataSource}. The
 * handler uses ordinary JDBC against a real H2 database behind HikariCP; the gate is what keeps too
 * many requests from reaching that pool at once.
 */
public final class JdbcExample {
  private JdbcExample() {}

  /**
   * Builds an application with a one-permit gate around its route.
   *
   * @param source the application's pool, never closed by the gate
   * @param handler the work to protect, for example a handler that checks out a connection
   * @return a configured application, not yet started
   */
  public static Application create(DataSource source, Handler handler) {
    var app = Axiom.create();
    app.get("/orders", handler);
    Jdbc.builder(app, source).maxConnections(1).wait(Duration.ofMillis(200)).build().register();
    return app;
  }

  /**
   * Serves the gated route on http://127.0.0.1:8080/ until the process stops. The pool is closed
   * with the application; the gate never closes a source it does not own.
   *
   * @param args unused
   * @throws Exception if the listener cannot start
   */
  public static void main(String[] args) throws Exception {
    var pool = Providers.jdbc("jdbc-example");
    var ids = new AtomicInteger();
    var app =
        create(
            pool,
            ctx -> {
              try (Connection connection = pool.getConnection();
                  PreparedStatement insert =
                      connection.prepareStatement(
                          "INSERT INTO jdbc_events (id, note) VALUES (?, ?)")) {
                insert.setLong(1, ids.incrementAndGet());
                insert.setString(2, "order placed");
                insert.executeUpdate();
              }
              return ctx.text("order placed");
            });
    app.onClose(pool::close);
    app.closeOnJvmShutdown();
    var server = app.listen(8080);
    System.out.println("Gated JDBC work on http://127.0.0.1:8080/orders");
    server.termination().toCompletableFuture().join();
  }
}
