package com.jsgalactic.axiom.jta;

import static org.assertj.core.api.Assertions.assertThat;

import com.jsgalactic.axiom.Axiom;
import com.jsgalactic.axiom.context.Context;
import com.jsgalactic.axiom.context.Middleware;
import com.jsgalactic.axiom.test.TestClient;
import jakarta.transaction.Status;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Uses only reflection and JDK types to reach the JTA adapter, the way an integration that must not
 * compile against {@code axiom-jta} would. The transaction manager is the real Narayana
 * coordinator.
 */
class JtaLookupTest {
  @TempDir static Path bootStore;
  @TempDir Path objectStore;
  private static TransactionManager manager;

  @BeforeAll
  static void startNarayana() throws Exception {
    manager = Narayana.start(bootStore);
  }

  @BeforeEach
  void isolateObjectStore() {
    Narayana.useStore(objectStore);
  }

  @Test
  void discoversLookupByServiceLoaderAndCallsItWithJdkTypes() throws Exception {
    Class<?> jtaType = Class.forName("com.jsgalactic.axiom.jta.Jta");
    Object builder = jtaType.getMethod("builder", Object.class).invoke(null, manager);
    Object jta = builder.getClass().getMethod("build").invoke(builder);
    Middleware boundary = (Middleware) jtaType.getMethod("transaction").invoke(jta);
    Class<?> contextType = Class.forName("com.jsgalactic.axiom.jta.TransactionContext");
    Method contextOf = jtaType.getMethod("context", Context.class);
    Method mark = contextType.getMethod("setRollbackOnly");

    Class<?> lookupType = Class.forName("com.jsgalactic.axiom.jta.spi.JtaTransactionLookup");
    Object lookup = ServiceLoader.load(lookupType).iterator().next();
    Method active = lookupType.getMethod("active", Object.class);
    Method status = lookupType.getMethod("status", Object.class);
    Method rollbackOnly = lookupType.getMethod("rollbackOnly", Object.class);
    var associated = new AtomicReference<Transaction>();

    var app = Axiom.create();
    app.get(
        "/lookup",
        ctx -> {
          assertThat((boolean) active.invoke(lookup, ctx)).isTrue();
          assertThat((String) status.invoke(lookup, ctx)).isEqualTo("ACTIVE");
          assertThat((boolean) rollbackOnly.invoke(lookup, ctx)).isFalse();
          associated.set(manager.getTransaction());
          Object transaction = ((Optional<?>) contextOf.invoke(null, ctx)).orElseThrow();
          mark.invoke(transaction);
          assertThat((boolean) rollbackOnly.invoke(lookup, ctx)).isTrue();
          return ctx.text("ok");
        },
        boundary);

    try (var client = TestClient.start(app)) {
      assertThat(client.get("/lookup").status()).isEqualTo(200);
    }

    assertThat(associated.get().getStatus()).isEqualTo(Status.STATUS_ROLLEDBACK);
    assertThat(manager.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
    assertThat((boolean) active.invoke(lookup, new Object())).isFalse();
    assertThat((String) status.invoke(lookup, new Object())).isEqualTo("INACTIVE");
  }
}
