package com.jsgalactic.axiom.benchmark.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class StatisticsTest {
  @Test
  void computesNearestRankPercentilesFromRetainedSamples() {
    var samples =
        List.of(
            new Sample(1, 0, 100, 200, null),
            new Sample(2, 1, 200, 200, null),
            new Sample(3, 2, 300, 200, null),
            new Sample(4, 3, 400, 200, null),
            new Sample(5, 4, 500, 200, null));

    var summary = Statistics.from(samples, 3, 8, 0, 0, 2, false);

    assertThat(summary.completed()).isEqualTo(5);
    assertThat(summary.warmupCompleted()).isEqualTo(3);
    assertThat(summary.scheduled()).isEqualTo(8);
    assertThat(summary.p50Micros()).isEqualTo(300);
    assertThat(summary.p95Micros()).isEqualTo(500);
    assertThat(summary.p99Micros()).isEqualTo(500);
    assertThat(summary.maxMicros()).isEqualTo(500);
    assertThat(summary.unexpectedErrors()).isZero();
    assertThat(summary.saturated()).isFalse();
  }

  @Test
  void countsErrorsAndClientSaturation() {
    var samples =
        List.of(
            new Sample(1, 0, 100, 200, null),
            new Sample(2, 1, 200, 503, null),
            new Sample(3, 2, 300, -1, "IOException"));

    var summary = Statistics.from(samples, 0, 10, 2, 1, 4, false);

    assertThat(summary.unexpectedErrors()).isEqualTo(2);
    assertThat(summary.overruns()).isEqualTo(2);
    assertThat(summary.saturationRejections()).isEqualTo(1);
    assertThat(summary.peakInFlight()).isEqualTo(4);
    assertThat(summary.saturated()).isTrue();
  }

  @Test
  void marksInterruptionAsSaturation() {
    var summary = Statistics.from(List.of(), 0, 0, 0, 0, 0, true);

    assertThat(summary.interrupted()).isTrue();
    assertThat(summary.saturated()).isTrue();
    assertThat(summary.p50Micros()).isZero();
  }

  @Test
  void medianAndRangeAreDeterministic() {
    assertThat(Statistics.median(List.of(9L, 1L, 4L, 7L))).isEqualTo(5);
    assertThat(Statistics.median(List.of(9L, 1L, 4L))).isEqualTo(4);
    assertThat(Statistics.median(List.of())).isZero();
    assertThat(Statistics.range(List.of(9L, 1L, 4L))).containsExactly(1L, 9L);
    assertThat(Statistics.range(List.of())).containsExactly(0L, 0L);
  }
}
