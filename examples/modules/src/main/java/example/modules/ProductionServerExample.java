package example.modules;

import com.jsgalactic.axiom.Axiom;
import com.jsgalactic.axiom.application.Application;
import com.jsgalactic.axiom.jdbc.Jdbc;
import com.jsgalactic.axiom.jpa.Jpa;
import com.jsgalactic.axiom.jta.Jta;
import com.zaxxer.hikari.HikariDataSource;
import example.modules.persistence.Order;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionManager;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A local, production-style server: a real HTTP listener, a HikariCP/H2 DataSource behind the JDBC
 * gate, a real Hibernate persistence unit behind the JPA boundary and Narayana behind the JTA
 * boundary. The {@code /combined} route passes through all three boundaries in one request.
 */
public final class ProductionServerExample {
  private ProductionServerExample() {}

  /**
   * Builds the assembled application from providers owned by the caller.
   *
   * @param stack the real providers and their outcome counters
   * @return a configured application, not yet started
   */
  public static Application create(Stack stack) {
    var app = Axiom.create();
    var jdbc =
        Jdbc.builder(app, stack.pool()).maxConnections(2).wait(Duration.ofSeconds(1)).build();
    jdbc.register();
    var jta = Jta.builder(stack.manager()).timeout(Duration.ofSeconds(5)).build();
    var jpa = Jpa.builder().entityManagerFactory(stack.factory()).build();
    app.use(jta.transaction());
    app.use(jpa.transaction());
    var ids = new AtomicInteger();
    app.get(
        "/combined",
        ctx -> {
          stack.manager().getTransaction().registerSynchronization(recordOutcome(stack));
          EntityManager manager = jpa.entityManager(ctx);
          long id = ids.incrementAndGet();
          manager.persist(new Order(id, "combined"));
          try (Connection connection = jdbc.dataSource().getConnection();
              PreparedStatement insert =
                  connection.prepareStatement("INSERT INTO jdbc_events (id, note) VALUES (?, ?)")) {
            insert.setLong(1, id);
            insert.setString(2, "combined");
            insert.executeUpdate();
          }
          return ctx.text("combined");
        });
    app.get(
        "/conflict",
        ctx -> {
          stack.manager().getTransaction().registerSynchronization(recordOutcome(stack));
          return ctx.status(409).text("conflict");
        });
    return app;
  }

  private static Synchronization recordOutcome(Stack stack) {
    return new Synchronization() {
      @Override
      public void beforeCompletion() {}

      @Override
      public void afterCompletion(int status) {
        if (status == Status.STATUS_COMMITTED) {
          stack.commits().incrementAndGet();
        } else {
          stack.rollbacks().incrementAndGet();
        }
      }
    };
  }

  /**
   * Starts the assembled server on {@code -Daxiom.port} (8080 by default) until the process stops.
   *
   * @param args unused
   * @throws Exception if a provider or the listener cannot start
   */
  public static void main(String[] args) throws Exception {
    var stack = Stack.create();
    var app = create(stack);
    app.onClose(stack::close);
    app.closeOnJvmShutdown();
    var server = app.listen(Integer.getInteger("axiom.port", 8080));
    System.out.println(
        "Full stack on http://127.0.0.1:" + server.localAddress().getPort() + "/combined");
    server.termination().toCompletableFuture().join();
  }

  /** The application-owned providers and the transaction outcomes observed by the live server. */
  public record Stack(
      HikariDataSource pool,
      EntityManagerFactory factory,
      TransactionManager manager,
      Path store,
      AtomicInteger commits,
      AtomicInteger rollbacks)
      implements AutoCloseable {

    /**
     * Creates a private H2 database, Hikari pool, Hibernate factory and Narayana coordinator.
     *
     * @return the providers, owned by the caller
     * @throws Exception if a provider cannot be created
     */
    public static Stack create() throws Exception {
      var store = Providers.objectStore();
      return new Stack(
          Providers.jdbc("production-example"),
          Providers.persistence("production-example"),
          Providers.jta(store),
          store,
          new AtomicInteger(),
          new AtomicInteger());
    }

    @Override
    public void close() {
      Providers.shutdownJta();
      factory.close();
      pool.close();
      try {
        Providers.delete(store);
      } catch (IOException failure) {
        throw new IllegalStateException("Could not remove the Narayana object store", failure);
      }
    }
  }
}
