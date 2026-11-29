package com.jsgalactic.axiom.http.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jsgalactic.axiom.application.ManagementOptions;
import com.jsgalactic.axiom.lifecycle.ListenerOptions;
import com.jsgalactic.axiom.lifecycle.TlsOptions;
import com.jsgalactic.axiom.observability.Health;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Real-socket proof that management TLS can use a certificate of its own. */
@Tag("integration")
class ManagementTlsTest {
  @Test
  void usesTheManagementCertificateInsteadOfTheApplicationOne() throws Exception {
    try (var tls = new TlsFixture();
        var fixture = new Fixture()) {
      var applicationIdentity = tls.identity("application");
      var managementIdentity = tls.identity("management");
      Health.builder(fixture.app).build();
      fixture.app.management(
          ManagementOptions.builder()
              .port(0)
              .tls(TlsOptions.pem(managementIdentity.chain(), managementIdentity.key()))
              .build());
      var application =
          (NettyServer)
              fixture.app.listen(
                  new InetSocketAddress("127.0.0.1", 0),
                  ListenerOptions.builder()
                      .tls(TlsOptions.pem(applicationIdentity.chain(), applicationIdentity.key()))
                      .build());
      var management = fixture.app.managementServer().orElseThrow();

      try (var socket =
          connect(management, TlsFixture.client(managementIdentity.certificate(), null))) {
        assertThat(socket.getSession().getProtocol()).isEqualTo("TLSv1.3");
        assertThat(get(socket, "/health/live")).contains("HTTP/1.1 200");
      }
      // The application's certificate does not authenticate the management listener.
      assertThatThrownBy(
              () -> connect(management, TlsFixture.client(applicationIdentity.certificate(), null)))
          .isInstanceOf(IOException.class);
      // The application listener still presents its own certificate.
      try (var socket =
          connect(application, TlsFixture.client(applicationIdentity.certificate(), null))) {
        assertThat(get(socket, "/missing")).contains("HTTP/1.1 404");
      }
    }
  }

  private static SSLSocket connect(com.jsgalactic.axiom.lifecycle.Server server, SSLContext client)
      throws IOException {
    var address = server.localAddress();
    var socket =
        (SSLSocket)
            client.getSocketFactory().createSocket(address.getHostString(), address.getPort());
    socket.startHandshake();
    return socket;
  }

  private static String get(SSLSocket socket, String path) throws IOException {
    socket
        .getOutputStream()
        .write(
            ("GET " + path + " HTTP/1.1\r\nHost: localhost\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
    socket.getOutputStream().flush();
    return new String(socket.getInputStream().readNBytes(128), StandardCharsets.US_ASCII);
  }
}
