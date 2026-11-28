package com.jsgalactic.axiom.benchmark.server;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Derives summary values from retained per-request samples. */
final class Statistics {
  private Statistics() {}

  /**
   * Computes a summary from samples without discarding them.
   *
   * @param samples all measured samples of a trial
   * @param warmupCompleted requests completed during warmup, kept separate from measurements
   * @param scheduled ticks emitted by the fixed-rate scheduler
   * @param overruns ticks the scheduler was late by at least one interval
   * @param saturationRejections requests not started because all connections were busy
   * @param peakInFlight largest observed concurrent in-flight count
   * @param interrupted whether the measurement was cut short by interruption
   * @return the computed summary
   */
  static Summary from(
      List<Sample> samples,
      long warmupCompleted,
      long scheduled,
      long overruns,
      long saturationRejections,
      int peakInFlight,
      boolean interrupted) {
    var latencies = new ArrayList<Long>(samples.size());
    long errors = 0;
    for (Sample sample : samples) {
      latencies.add(sample.latencyMicros());
      if (sample.error() != null || sample.status() != 200) {
        errors++;
      }
    }
    latencies.sort(Comparator.naturalOrder());
    boolean saturated = overruns > 0 || saturationRejections > 0 || interrupted;
    return new Summary(
        samples.size(),
        warmupCompleted,
        scheduled,
        errors,
        percentile(latencies, 0.50),
        percentile(latencies, 0.95),
        percentile(latencies, 0.99),
        latencies.isEmpty() ? 0 : latencies.getLast(),
        overruns,
        saturationRejections,
        peakInFlight,
        saturated,
        interrupted);
  }

  /**
   * Returns the nearest-rank percentile of an already sorted list.
   *
   * @param sorted ascending latencies in microseconds
   * @param quantile quantile in the range 0 to 1
   * @return the selected sample, or zero for no samples
   */
  static long percentile(List<Long> sorted, double quantile) {
    if (sorted.isEmpty()) {
      return 0;
    }
    int rank = (int) Math.ceil(quantile * sorted.size());
    return sorted.get(Math.max(0, Math.min(sorted.size() - 1, rank - 1)));
  }

  /**
   * Computes the median of long values using the same nearest-rank rule.
   *
   * @param values values, copied before sorting
   * @return median, or zero for no values
   */
  static long median(List<Long> values) {
    var sorted = new ArrayList<>(values);
    sorted.sort(Comparator.naturalOrder());
    int size = sorted.size();
    if (size == 0) {
      return 0;
    }
    if (size % 2 == 1) {
      return sorted.get(size / 2);
    }
    return (sorted.get(size / 2 - 1) + sorted.get(size / 2)) / 2;
  }

  /**
   * Computes the inclusive minimum and maximum of long values.
   *
   * @param values values
   * @return a two-element list of minimum and maximum, or zeros for no values
   */
  static List<Long> range(List<Long> values) {
    if (values.isEmpty()) {
      return List.of(0L, 0L);
    }
    long min = Long.MAX_VALUE;
    long max = Long.MIN_VALUE;
    for (long value : values) {
      min = Math.min(min, value);
      max = Math.max(max, value);
    }
    return List.of(min, max);
  }

  /**
   * Summary of one measured trial, computed only from retained samples.
   *
   * @param completed measured samples retained
   * @param warmupCompleted requests completed before the measurement window
   * @param scheduled fixed-rate ticks emitted
   * @param unexpectedErrors samples with a non-200 status or an error
   * @param p50Micros nearest-rank 50th percentile latency
   * @param p95Micros nearest-rank 95th percentile latency
   * @param p99Micros nearest-rank 99th percentile latency
   * @param maxMicros largest retained latency
   * @param overruns late scheduler ticks
   * @param saturationRejections requests skipped because the connection bound was full
   * @param peakInFlight largest concurrent in-flight count
   * @param saturated whether the client may have limited the offered load
   * @param interrupted whether the measurement was cut short
   */
  record Summary(
      long completed,
      long warmupCompleted,
      long scheduled,
      long unexpectedErrors,
      long p50Micros,
      long p95Micros,
      long p99Micros,
      long maxMicros,
      long overruns,
      long saturationRejections,
      int peakInFlight,
      boolean saturated,
      boolean interrupted) {}
}
