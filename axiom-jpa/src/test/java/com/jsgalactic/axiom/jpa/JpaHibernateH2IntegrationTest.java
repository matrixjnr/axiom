package com.jsgalactic.axiom.jpa;

import static org.assertj.core.api.Assertions.assertThat;

import com.jsgalactic.axiom.Axiom;
import com.jsgalactic.axiom.context.Context;
import com.jsgalactic.axiom.lifecycle.Server;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Real Hibernate, H2 and a live HTTP listener: committed and rolled-back rows are observable. */
@Tag("integration")
class JpaHibernateH2IntegrationTest {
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
  void listenerCommitsTheSuccessRouteAndRollsBackTheConflictRoute() throws Exception {
    EntityManagerFactory factory = TestFactory.create();
    var jpa = Jpa.builder().entityManagerFactory(factory).build();
    var managers = jpa.entityManagers();
    var seen = new AtomicReference<EntityManager>();
    var contextSeen = new AtomicReference<Context>();
    var app = Axiom.create();
    app.use(jpa.transaction());
    app.get(
        "/items",
        ctx -> {
          contextSeen.set(ctx);
          EntityManager manager = jpa.entityManager(ctx);
          seen.set(manager);
          TestFactory.persist(manager, 100L);
          return ctx.text("created");
        });
    app.get(
        "/conflict",
        ctx -> {
          TestFactory.persist(jpa.entityManager(ctx), 101L);
          return ctx.status(409).text("conflict");
        });

    try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
      var server = app.listen(0);
      try {
        assertThat(get(client, server, "/items").statusCode()).isEqualTo(200);
        assertThat(get(client, server, "/conflict").statusCode()).isEqualTo(409);
      } finally {
        server.close();
        server.termination().toCompletableFuture().get(10, TimeUnit.SECONDS);
      }
    } finally {
      app.close();
    }

    assertThat(TestFactory.count(factory)).isEqualTo(1);
    assertThat(TestFactory.name(factory, 100L)).isEqualTo("item-100");
    assertThat(seen.get().isOpen()).isFalse();
    assertThat(managers.has(contextSeen.get())).isFalse();
    assertThat(factory.isOpen()).isTrue();
    factory.close();
    assertThat(factory.isOpen()).isFalse();
  }
}
