package com.jsgalactic.axiom.jta;

import static org.assertj.core.api.Assertions.assertThat;

import com.jsgalactic.axiom.Axiom;
import com.jsgalactic.axiom.lifecycle.Server;
import jakarta.transaction.Status;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Real Narayana boundaries behind a live HTTP listener, observed through transaction status. */
@Tag("integration")
class JtaNarayanaLiveTest {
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

  private static HttpResponse<String> get(HttpClient client, Server server, String path)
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
  void successAndConflictCompleteDifferentOutcomesAndLeaveNoAssociation() throws Exception {
    var committed = new AtomicReference<Transaction>();
    var rolledBack = new AtomicReference<Transaction>();
    var jta = Jta.builder(manager).build();
    var app = Axiom.create();
    app.use(jta.transaction());
    app.get(
        "/orders",
        ctx -> {
          committed.set(manager.getTransaction());
          return ctx.text("created");
        });
    app.get(
        "/conflict",
        ctx -> {
          rolledBack.set(manager.getTransaction());
          return ctx.status(409).text("conflict");
        });

    try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
      var server = app.listen(0);
      try {
        assertThat(get(client, server, "/orders").statusCode()).isEqualTo(200);
        assertThat(get(client, server, "/conflict").statusCode()).isEqualTo(409);
      } finally {
        server.close();
        server.termination().toCompletableFuture().get(10, TimeUnit.SECONDS);
      }
    } finally {
      app.close();
    }

    assertThat(committed.get().getStatus()).isEqualTo(Status.STATUS_COMMITTED);
    assertThat(rolledBack.get().getStatus()).isEqualTo(Status.STATUS_ROLLEDBACK);
    assertThat(manager.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
  }

  @Test
  void nestedBoundariesSuspendAndResumeOverALiveListener() throws Exception {
    var jta = Jta.builder(manager).build();
    var inner = new AtomicReference<Transaction>();
    var outer = new AtomicReference<Transaction>();
    var outerStatus = new AtomicReference<Integer>();
    var app = Axiom.create();
    app.use(jta.transaction());
    app.use((ctx, next) -> {
      var response = next.run();
      outer.set(manager.getTransaction());
      outerStatus.set(manager.getStatus());
      return response;
    });
    app.get(
        "/nested",
        ctx -> {
          inner.set(manager.getTransaction());
          return ctx.text("inner");
        },
        jta.transaction());

    try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
      var server = app.listen(0);
      try {
        assertThat(get(client, server, "/nested").statusCode()).isEqualTo(200);
      } finally {
        server.close();
        server.termination().toCompletableFuture().get(10, TimeUnit.SECONDS);
      }
    } finally {
      app.close();
    }

    assertThat(inner.get()).isNotSameAs(outer.get());
    assertThat(outerStatus.get()).isEqualTo(Status.STATUS_ACTIVE);
    assertThat(inner.get().getStatus()).isEqualTo(Status.STATUS_COMMITTED);
    assertThat(outer.get().getStatus()).isEqualTo(Status.STATUS_COMMITTED);
    assertThat(manager.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
  }
}
