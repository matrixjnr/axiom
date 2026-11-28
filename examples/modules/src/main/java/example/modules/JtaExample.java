package example.modules;

import com.jsgalactic.axiom.Axiom;
import com.jsgalactic.axiom.application.Application;
import com.jsgalactic.axiom.context.Handler;
import com.jsgalactic.axiom.jta.Jta;
import jakarta.transaction.TransactionManager;
import java.io.IOException;
import java.time.Duration;

/**
 * Wraps handlers in transactions supplied by the application. The example runs Narayana, a real JTA
 * coordinator, and leaves the manager's lifecycle to the application that created it.
 */
public final class JtaExample {
  private JtaExample() {}

  /**
   * Builds an application whose requests run inside the manager's transactions.
   *
   * @param manager an application-owned JTA transaction manager
   * @return a configured application, not yet started
   */
  public static Application create(TransactionManager manager) {
    return create(
        manager,
        ctx ->
            ctx.text(
                Jta.context(ctx).map(transaction -> transaction.status().name()).orElse("none")));
  }

  /**
   * Builds the same application with a caller-supplied handler, so a test can observe the real
   * transaction outcome from inside the boundary.
   *
   * @param manager an application-owned JTA transaction manager
   * @param orders handler for {@code POST /orders}
   * @return a configured application, not yet started
   */
  public static Application create(TransactionManager manager, Handler orders) {
    return create(manager, orders, ctx -> ctx.status(409).text("conflict"));
  }

  /**
   * Builds the application with caller-supplied handlers, so a test can observe both transaction
   * outcomes from inside the boundaries.
   *
   * @param manager an application-owned JTA transaction manager
   * @param orders handler for {@code POST /orders}
   * @param conflict handler for {@code GET /conflict}
   * @return a configured application, not yet started
   */
  public static Application create(TransactionManager manager, Handler orders, Handler conflict) {
    var jta = Jta.builder(manager).timeout(Duration.ofSeconds(5)).build();
    var app = Axiom.create();
    app.use(jta.transaction());
    app.post("/orders", orders);
    app.get("/conflict", conflict);
    return app;
  }

  /**
   * Serves the transactional routes on http://127.0.0.1:8080/ until the process stops. Narayana is
   * shut down and its private object store removed together with the application.
   *
   * @param args unused
   * @throws Exception if the listener cannot start
   */
  public static void main(String[] args) throws Exception {
    var store = Providers.objectStore();
    var manager = Providers.jta(store);
    var app = create(manager);
    app.onClose(() -> {
      Providers.shutdownJta();
      try {
        Providers.delete(store);
      } catch (IOException failure) {
        throw new IllegalStateException("Could not remove the Narayana object store", failure);
      }
    });
    app.closeOnJvmShutdown();
    var server = app.listen(8080);
    System.out.println("JTA boundaries on http://127.0.0.1:8080/orders");
    server.termination().toCompletableFuture().join();
  }
}
