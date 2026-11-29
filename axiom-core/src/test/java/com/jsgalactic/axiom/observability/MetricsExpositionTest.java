package com.jsgalactic.axiom.observability;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class MetricsExpositionTest {
  @Test
  void implementationsWithoutAnExpositionServeNoText() {
    assertThat(Metrics.NOOP.prometheusText()).isEmpty();
    assertThat(
            new Metrics() {
              @Override
              public Counter counter(String name, String... tags) {
                return Metrics.NOOP.counter(name, tags);
              }

              @Override
              public Gauge gauge(String name, String... tags) {
                return Metrics.NOOP.gauge(name, tags);
              }

              @Override
              public Timer timer(String name, String... tags) {
                return Metrics.NOOP.timer(name, tags);
              }
            }.prometheusText())
        .isEmpty();
  }
}
