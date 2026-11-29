package com.jsgalactic.axiom.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RegistryExpositionTest {
  @Test
  void registryExposesItsPrometheusTextThroughTheCoreSpi() {
    var registry = MetricsRegistry.create();
    registry.counter("shop.orders", "kind", "book").increment();
    assertThat(registry.prometheusText()).contains(PrometheusText.render(registry));
    assertThat(registry.prometheusText().orElseThrow())
        .contains("shop_orders_total{kind=\"book\"} 1");
  }
}
