package com.jsgalactic.axiom.jta;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jsgalactic.axiom.Axiom;
import com.jsgalactic.axiom.error.ConflictException;
import com.jsgalactic.axiom.http.Response;
import com.jsgalactic.axiom.test.TestClient;
import jakarta.transaction.Status;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Deterministic coverage of the boundary with Narayana's real JTA coordinator. */
@Timeout(30)
class JtaTest {
  private static final long WAIT_SECONDS = 5;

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

  @AfterAll
  static void stopNarayana() {
    Narayana.shutdown();
  }

  private static String text(Response response) {
    return response.body() instanceof String value
        ? value
        : new String((byte[]) response.body(), StandardCharsets.UTF_8);
  }

  private static void assertProblem(Response response, int status, String code) {
    assertThat(response.status()).isEqualTo(status);
    assertThat(text(response)).contains("\"code\":\"" + code + "\"");
  }

  @Test
  void commitsSuccessfulResponseAndBindsRequestScopedContext() throws Exception {
    var jta = Jta.builder(manager).timeout(Duration.ofMillis(1500)).build();
    var seen = new AtomicReference<TransactionContext>();
    var associated = new AtomicReference<Transaction>();
    var app = Axiom.create();
    app.get(
        "/ok",
        ctx -> {
          var transaction = Jta.context(ctx).orElseThrow();
          seen.set(transaction);
          associated.set(manager.getTransaction());
          assertThat(transaction.active()).isTrue();
          assertThat(transaction.status()).isEqualTo(TransactionStatus.ACTIVE);
          assertThat(transaction.rollbackOnly()).isFalse();
          assertThat(transaction.timeout()).contains(Duration.ofMillis(1500));
          assertThat(transaction.outcome()).isEqualTo(TransactionOutcome.PENDING);
          return ctx.text("done");
        },
        jta.transaction());

    try (var client = TestClient.start(app)) {
      var response = client.get("/ok");
      assertThat(response.status()).isEqualTo(200);
      assertThat(text(response)).isEqualTo("done");
    }

    assertThat(associated.get().getStatus()).isEqualTo(Status.STATUS_COMMITTED);
    assertThat(manager.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
    assertThat(seen.get().active()).isFalse();
    assertThat(seen.get().status()).isEqualTo(TransactionStatus.COMMITTED);
    assertThat(seen.get().outcome()).isEqualTo(TransactionOutcome.COMMITTED);
  }

  @Test
  void rollsBackProblemResponseWithoutCommitting() throws Exception {
    var associated = new AtomicReference<Transaction>();
    var app = Axiom.create();
    app.get(
        "/conflict",
        ctx -> {
          associated.set(manager.getTransaction());
          return ctx.status(409).text("conflict");
        },
        Jta.builder(manager).build().transaction());

    try (var client = TestClient.start(app)) {
      assertThat(client.get("/conflict").status()).isEqualTo(409);
    }

    assertThat(associated.get().getStatus()).isEqualTo(Status.STATUS_ROLLEDBACK);
    assertThat(manager.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
  }

  @Test
  void rollsBackExceptionAndDecoratesMappedFailure() throws Exception {
    var associated = new AtomicReference<Transaction>();
    var app = Axiom.create();
    app.get(
        "/boom",
        ctx -> {
          associated.set(manager.getTransaction());
          throw new ConflictException("order_conflict");
        },
        Jta.builder(manager).build().transaction());

    try (var client = TestClient.start(app)) {
      var response = client.get("/boom");
      assertProblem(response, 409, "order_conflict");
      assertThat(response.headers().get("X-Axiom-Transaction")).isEqualTo("rolled_back");
    }

    assertThat(associated.get().getStatus()).isEqualTo(Status.STATUS_ROLLEDBACK);
    assertThat(manager.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
  }

  @Test
  void setRollbackOnlyKeepsResponseButForcesRollback() throws Exception {
    var seen = new AtomicReference<TransactionContext>();
    var associated = new AtomicReference<Transaction>();
    var app = Axiom.create();
    app.get(
        "/marked",
        ctx -> {
          var transaction = Jta.context(ctx).orElseThrow();
          associated.set(manager.getTransaction());
          transaction.setRollbackOnly();
          assertThat(transaction.rollbackOnly()).isTrue();
          assertThat(transaction.status()).isEqualTo(TransactionStatus.MARKED_ROLLBACK);
          seen.set(transaction);
          return ctx.text("ok");
        },
        Jta.builder(manager).build().transaction());

    try (var client = TestClient.start(app)) {
      assertThat(client.get("/marked").status()).isEqualTo(200);
    }

    assertThat(associated.get().getStatus()).isEqualTo(Status.STATUS_ROLLEDBACK);
    assertThat(manager.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
    assertThat(seen.get().outcome()).isEqualTo(TransactionOutcome.ROLLED_BACK);
    assertThatThrownBy(seen.get()::setRollbackOnly).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void nestedScopesSuspendAndResumeTheOuterTransaction() throws Exception {
    var jta = Jta.builder(manager).build();
    var entered = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var inner = new AtomicReference<Transaction>();
    var outerAfterResume = new AtomicReference<Transaction>();
    var outerStatusAfterResume = new AtomicReference<Integer>();
    var app = Axiom.create();
    app.use(jta.transaction());
    app.use((ctx, next) -> {
      var response = next.run();
      outerAfterResume.set(manager.getTransaction());
      outerStatusAfterResume.set(manager.getStatus());
      return response;
    });
    app.get(
        "/nested",
        ctx -> {
          inner.set(manager.getTransaction());
          entered.countDown();
          if (!resume.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
            throw new IllegalStateException("handler was not resumed");
          }
          assertThat(manager.getStatus()).isEqualTo(Status.STATUS_ACTIVE);
          return ctx.text("inner");
        },
        jta.transaction());

    try (var client = TestClient.start(app)) {
      var first =
          CompletableFuture.supplyAsync(() -> {
            try {
              return client.get("/nested");
            } catch (Exception failure) {
              throw new IllegalStateException(failure);
            }
          });
      assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
      resume.countDown();
      assertThat(first.get(WAIT_SECONDS, TimeUnit.SECONDS).status()).isEqualTo(200);
    }

    assertThat(inner.get()).isNotSameAs(outerAfterResume.get());
    assertThat(inner.get().getStatus()).isEqualTo(Status.STATUS_COMMITTED);
    assertThat(outerStatusAfterResume.get()).isEqualTo(Status.STATUS_ACTIVE);
    assertThat(outerAfterResume.get().getStatus()).isEqualTo(Status.STATUS_COMMITTED);
    assertThat(manager.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
  }

  @Test
  void restoresTransactionAssociatedBeforeTheBoundary() throws Exception {
    var associated = new AtomicReference<Transaction>();
    var app = Axiom.create();
    app.use((ctx, next) -> {
      manager.begin();
      associated.set(manager.getTransaction());
      try {
        var response = next.run();
        assertThat(manager.getTransaction()).isSameAs(associated.get());
        manager.commit();
        return response;
      } catch (Exception failure) {
        manager.rollback();
        throw failure;
      }
    });
    app.get("/inner", ctx -> ctx.text("ok"), Jta.builder(manager).build().transaction());

    try (var client = TestClient.start(app)) {
      assertThat(client.get("/inner").status()).isEqualTo(200);
    }

    assertThat(associated.get().getStatus()).isEqualTo(Status.STATUS_COMMITTED);
    assertThat(manager.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
  }

  @Test
  void rollbackRulesCanCommitAnExceptionTheErrorHandlerMapsToSuccess() throws Exception {
    var committed = new AtomicReference<Transaction>();
    var app = Axiom.create();
    app.get(
        "/expected",
        ctx -> {
          committed.set(manager.getTransaction());
          throw new IllegalArgumentException("expected");
        },
        Jta.builder(manager).noRollbackOn(IllegalArgumentException.class).build().transaction());

    try (var client = TestClient.start(app)) {
      assertThatThrownBy(() -> client.get("/expected"))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(committed.get().getStatus()).isEqualTo(Status.STATUS_COMMITTED);

    var rolledBack = new AtomicReference<Transaction>();
    var guarded = Axiom.create();
    guarded.get(
        "/expected",
        ctx -> {
          rolledBack.set(manager.getTransaction());
          throw new IllegalArgumentException("expected");
        },
        Jta.builder(manager)
            .noRollbackOn(IllegalArgumentException.class)
            .rollbackWhen(failure -> true)
            .build()
            .transaction());
    try (var client = TestClient.start(guarded)) {
      assertThatThrownBy(() -> client.get("/expected"))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(rolledBack.get().getStatus()).isEqualTo(Status.STATUS_ROLLEDBACK);
    assertThat(manager.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
  }

  @Test
  void rejectsInvalidConfigurationBeforeAnyTransactionIsBound() throws Exception {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> Jta.builder(new Object()))
        .withMessageContaining("TransactionManager");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> Jta.builder(manager).timeout(Duration.ZERO));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> Jta.builder(manager).timeout(Duration.ofDays(2)));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> Jta.builder(manager).problemStatus(TransactionFailure.COMMIT, 404));
    assertThat(manager.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
  }

  @Test
  void concurrentRequestsKeepIndependentContextsAndLeaveNoAssociation() throws Exception {
    var jta = Jta.builder(manager).build();
    var app = Axiom.create();
    var entered = new CountDownLatch(2);
    var resume = new CountDownLatch(1);
    var seen = new ConcurrentLinkedQueue<Transaction>();
    app.get(
        "/hold",
        ctx -> {
          seen.add(manager.getTransaction());
          entered.countDown();
          if (!resume.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
            throw new IllegalStateException("handler was not resumed");
          }
          assertThat(Jta.context(ctx).orElseThrow().active()).isTrue();
          return ctx.text("ok");
        },
        jta.transaction());
    app.get(
        "/plain",
        ctx -> {
          assertThat(Jta.context(ctx)).isEmpty();
          assertThat(manager.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
          return ctx.text("plain");
        });

    ExecutorService workers = Executors.newFixedThreadPool(2);
    try (var firstClient = TestClient.start(app);
        var secondClient = TestClient.start(app)) {
      try {
        Future<Response> first = workers.submit(() -> firstClient.get("/hold"));
        Future<Response> second = workers.submit(() -> secondClient.get("/hold"));
        assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        resume.countDown();
        assertThat(first.get(WAIT_SECONDS, TimeUnit.SECONDS).status()).isEqualTo(200);
        assertThat(second.get(WAIT_SECONDS, TimeUnit.SECONDS).status()).isEqualTo(200);
      } finally {
        resume.countDown();
        workers.shutdownNow();
        assertThat(workers.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
      }
      assertThat(firstClient.get("/plain").status()).isEqualTo(200);
    }

    assertThat(seen).hasSize(2);
    var iterator = seen.iterator();
    var one = iterator.next();
    var two = iterator.next();
    assertThat(one).isNotSameAs(two);
    assertThat(one.getStatus()).isEqualTo(Status.STATUS_COMMITTED);
    assertThat(two.getStatus()).isEqualTo(Status.STATUS_COMMITTED);
    assertThat(manager.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
  }
}
