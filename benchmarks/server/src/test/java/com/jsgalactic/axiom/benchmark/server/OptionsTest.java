package com.jsgalactic.axiom.benchmark.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class OptionsTest {
  @Test
  void parsesSmokeOptions() {
    Options options =
        Options.parse(
            new String[] {
              "--label", "smoke",
              "--order", "AB",
              "--rate", "40",
              "--connections", "4",
              "--warmup", "0ms",
              "--duration", "400ms",
              "--timeout", "5s",
              "--out", "reports/server-benchmark/smoke"
            });

    assertThat(options.rate()).isEqualTo(40);
    assertThat(options.connections()).isEqualTo(4);
    assertThat(options.warmup()).isEqualTo(Duration.ZERO);
    assertThat(options.duration()).isEqualTo(Duration.ofMillis(400));
    assertThat(options.timeoutMillis()).isEqualTo(5_000);
    assertThat(options.order()).containsExactly(Variant.PLAIN, Variant.JSON);
    assertThat(options.command()).contains("--order AB").contains("--label smoke");
  }

  @Test
  void defaultsToBalancedPairedOrder() {
    Options options = Options.parse(new String[] {"--rate", "10", "--out", "out"});

    assertThat(options.order())
        .containsExactly(
            Variant.PLAIN,
            Variant.JSON,
            Variant.JSON,
            Variant.PLAIN,
            Variant.JSON,
            Variant.PLAIN,
            Variant.PLAIN,
            Variant.JSON);
    assertThat(options.orderSpec()).isEqualTo("AB,BA,BA,AB");
    assertThat(options.command()).contains("--order AB,BA,BA,AB");
  }

  @Test
  void singleWorkloadOverridesDefaultOrder() {
    Options options =
        Options.parse(new String[] {"--rate", "10", "--out", "out", "--workload", "json"});

    assertThat(options.order()).isEqualTo(List.of(Variant.JSON));
  }

  @Test
  void rejectsInvalidSettings() {
    assertThatThrownBy(() -> Options.parse(new String[] {"--out", "out"}))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("--rate");
    assertThatThrownBy(() -> Options.parse(new String[] {"--rate", "0", "--out", "out"}))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> Options.parse(new String[] {"--rate", "10", "--out", "out", "--duration", "0ms"}))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> Options.parse(new String[] {"--rate", "10", "--out", "out", "--warmup", "-1s"}))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> Options.parse(new String[] {"--rate", "10", "--out", "out", "--bogus", "1"}))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Unknown option");
  }

  @Test
  void externalTargetRequiresSingleVariant() {
    assertThatThrownBy(() ->
            Options.parse(
                new String[] {"--rate", "10", "--out", "out", "--url", "http://127.0.0.1:8080"}))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Paired trials need an in-process Axiom server");
  }

  @Test
  void helpNeedsNoOtherOptions() {
    Options options = Options.parse(new String[] {"--help"});

    assertThat(options.help()).isTrue();
    assertThat(Options.usage()).contains("--order SPEC").contains("--rate N");
  }
}
