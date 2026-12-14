package com.jsgalactic.axiom.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jsgalactic.axiom.context.Middleware;
import com.jsgalactic.axiom.lifecycle.TlsOptions;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class ManagementOptionsTest {
  @Test
  void defaultsStayLoopbackBoundedAndOff() {
    var options = ManagementOptions.builder().build();
    assertThat(options.host()).isEqualTo("127.0.0.1");
    assertThat(options.port()).isZero();
    assertThat(options.tls()).isFalse();
    assertThat(options.tlsOptions()).isEmpty();
    assertThat(options.allowWildcardBind()).isFalse();
    assertThat(options.maxRequestBody()).isEqualTo(ManagementOptions.MAX_BODY_BYTES);
    assertThat(options.maxResponseBytes()).isEqualTo(ManagementOptions.MAX_RESPONSE_BYTES);
    assertThat(options)
        .hasToString(
            "ManagementOptions[host=127.0.0.1, port=0, tls=false, tlsOptions=reuse,"
                + " metricsAccess=none, allowWildcardBind=false, maxRequestBody=65536,"
                + " maxResponseBytes=65536]");
  }

  @Test
  void builderValidatesEverySetting() {
    assertThatThrownBy(() -> ManagementOptions.of(-1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("port");
    assertThatThrownBy(() -> ManagementOptions.of(65536))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("port");
    assertThatThrownBy(() -> ManagementOptions.builder().host(" ").build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("blank");
    assertThatThrownBy(() -> ManagementOptions.builder().maxRequestBody(-1).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("maxRequestBody");
    assertThatThrownBy(
            () -> ManagementOptions.builder().maxRequestBody(ManagementOptions.MAX_BODY_BYTES + 1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("maxRequestBody");
    assertThatThrownBy(() -> ManagementOptions.builder().maxResponseBytes(0).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("maxResponseBytes");
  }

  @Test
  void toBuilderKeepsExplicitSettings() {
    var options =
        ManagementOptions.builder()
            .host("10.0.0.5")
            .port(9090)
            .tls(true)
            .allowWildcardBind(true)
            .maxRequestBody(1024)
            .maxResponseBytes(2048)
            .build();
    var copy = options.toBuilder().build();
    assertThat(copy.host()).isEqualTo("10.0.0.5");
    assertThat(copy.port()).isEqualTo(9090);
    assertThat(copy.tls()).isTrue();
    assertThat(copy.allowWildcardBind()).isTrue();
    assertThat(copy.maxRequestBody()).isEqualTo(1024);
    assertThat(copy.maxResponseBytes()).isEqualTo(2048);
  }

  @Test
  void explicitTlsOptionsAreCopiedAndWinOverReuse() {
    var tls = TlsOptions.pem(Path.of("mgmt-chain.pem"), Path.of("mgmt-key.pem"));
    var options = ManagementOptions.builder().tls(true).tls(tls).build();
    assertThat(options.tls()).isTrue();
    assertThat(options.tlsOptions()).contains(tls);
    assertThat(options)
        .hasToString(
            "ManagementOptions[host=127.0.0.1, port=0, tls=true, tlsOptions=explicit, metricsAccess=none,"
                + " allowWildcardBind=false, maxRequestBody=65536, maxResponseBytes=65536]");
    var copy = options.toBuilder().build();
    assertThat(copy.tlsOptions()).contains(tls);
    assertThat(options.toBuilder().tls((TlsOptions) null).build().tlsOptions()).isEmpty();
  }

  @Test
  void metricsAccessIsOptionalAndCopied() {
    Middleware middleware = (ctx, next) -> next.run();
    var options = ManagementOptions.builder().metricsAccess(middleware).build();
    assertThat(options.metricsAccess()).containsSame(middleware);
    assertThat(options.toString()).contains("metricsAccess=set");
    assertThat(options.toBuilder().build().metricsAccess()).containsSame(middleware);
    assertThat(options.toBuilder().metricsAccess(null).build().metricsAccess()).isEmpty();
  }
}
