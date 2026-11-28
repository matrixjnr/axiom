package example.modules;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.transaction.Status;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import javax.sql.XADataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Drives the fully assembled server through a live listener, end to end. */
@Tag("integration")
class ProductionServerExampleTest {
  private static HttpResponse<String> get(HttpClient client, int port, String path)
      throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(10))
            .GET()
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void combinedRouteEnlistsHibernateInNarayanaAndLeavesRealCommittedState() throws Exception {
    var stack = ProductionServerExample.Stack.create();
    var app = ProductionServerExample.create(stack);
    try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
      var server = app.listen(0);
      try {
        int port = server.localAddress().getPort();
        assertThat(get(client, port, "/combined").statusCode()).isEqualTo(200);
        assertThat(get(client, port, "/conflict").statusCode()).isEqualTo(409);
        assertThat(get(client, port, "/jdbc").statusCode()).isEqualTo(200);
      } finally {
        server.close();
        server.termination().toCompletableFuture().get(10, TimeUnit.SECONDS);
      }
    } finally {
      app.close();
    }

    assertThat(stack.xaDataSource()).isInstanceOf(XADataSource.class);
    assertThat(stack.commits().get()).isEqualTo(1);
    assertThat(stack.rollbacks().get()).isEqualTo(1);
    // Fresh reads prove Narayana committed the XA write and rolled back the conflicting one.
    assertThat(Providers.orders(stack.factory())).isEqualTo(1);
    assertThat(Providers.hasOrder(stack.factory(), 1)).isTrue();
    assertThat(Providers.hasOrder(stack.factory(), 2)).isFalse();
    assertThat(Providers.jdbcEvents(stack.pool())).isEqualTo(1);
    assertThat(stack.manager().getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
    assertThat(stack.pool().isRunning()).isTrue();
    assertThat(stack.factory().isOpen()).isTrue();
    stack.close();
    assertThat(stack.pool().isRunning()).isFalse();
    assertThat(stack.factory().isOpen()).isFalse();
  }
}
