package example.modules;

import static org.assertj.core.api.Assertions.assertThat;

import com.jsgalactic.axiom.test.TestClient;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionManager;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JtaExampleTest {
  @TempDir Path store;

  @Test
  void commitsASuccessAndRollsBackAProblemResponseWithNarayana() throws Exception {
    TransactionManager manager = Providers.jta(store);
    var commits = new AtomicInteger();
    var rollbacks = new AtomicInteger();
    var app =
        JtaExample.create(
            manager,
            ctx -> {
              manager.getTransaction().registerSynchronization(record(commits, rollbacks));
              return ctx.text("created");
            },
            ctx -> {
              manager.getTransaction().registerSynchronization(record(commits, rollbacks));
              return ctx.status(409).text("conflict");
            });

    try (var client = TestClient.start(app)) {
      var created = client.post("/orders", "text/plain", "one");
      assertThat(created.status()).isEqualTo(200);
      assertThat(client.get("/conflict").status()).isEqualTo(409);
    } finally {
      Providers.shutdownJta();
    }

    assertThat(commits.get()).isEqualTo(1);
    assertThat(rollbacks.get()).isEqualTo(1);
    assertThat(manager.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
    Providers.delete(store);
  }

  private static Synchronization record(AtomicInteger commits, AtomicInteger rollbacks) {
    return new Synchronization() {
      @Override
      public void beforeCompletion() {}

      @Override
      public void afterCompletion(int status) {
        if (status == Status.STATUS_COMMITTED) {
          commits.incrementAndGet();
        } else {
          rollbacks.incrementAndGet();
        }
      }
    };
  }
}
