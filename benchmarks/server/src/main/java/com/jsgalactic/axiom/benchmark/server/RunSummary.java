package com.jsgalactic.axiom.benchmark.server;

import java.util.ArrayList;
import java.util.List;

/**
 * Machine-readable run summary computed from retained trials.
 *
 * @param label run label
 * @param command canonical command
 * @param environmentFile environment evidence file
 * @param notice policy note that accompanies every summary
 * @param attempts every attempt, including failed ones and their reasons
 * @param variants per-variant medians and ranges computed from completed trials
 */
record RunSummary(
    String label,
    String command,
    String environmentFile,
    String notice,
    List<Attempt> attempts,
    List<VariantSummary> variants) {

  static final String POLICY =
      "Evidence-format output from a shared host. No performance claim, capacity figure, target "
          + "or framework ranking is published. Resource counters cover this whole JVM, including "
          + "the load generator, and are not server-only measurements.";

  /**
   * Builds a summary from all attempts without dropping failures.
   *
   * @param options harness options
   * @param trials retained trials in order
   * @return the summary
   */
  static RunSummary from(Options options, List<Trial> trials) {
    var attempts = new ArrayList<Attempt>();
    for (Trial trial : trials) {
      attempts.add(
          new Attempt(
              trial.index(), trial.variant().id(), trial.status(), trial.reason(), trial.client()));
    }
    var variants = new ArrayList<VariantSummary>();
    for (Variant variant : Variant.values()) {
      var completed =
          trials.stream()
              .filter(trial -> trial.variant() == variant && trial.client() != null)
              .map(Trial::client)
              .toList();
      if (completed.isEmpty()) {
        continue;
      }
      var metrics = new ArrayList<Metric>();
      metrics.add(
          metric(
              "completedRequests",
              "requests",
              completed.stream().map(Statistics.Summary::completed).toList()));
      metrics.add(
          metric(
              "p50Latency",
              "microseconds",
              completed.stream().map(Statistics.Summary::p50Micros).toList()));
      metrics.add(
          metric(
              "p95Latency",
              "microseconds",
              completed.stream().map(Statistics.Summary::p95Micros).toList()));
      metrics.add(
          metric(
              "p99Latency",
              "microseconds",
              completed.stream().map(Statistics.Summary::p99Micros).toList()));
      metrics.add(
          metric(
              "unexpectedErrors",
              "requests",
              completed.stream().map(Statistics.Summary::unexpectedErrors).toList()));
      variants.add(new VariantSummary(variant.id(), completed.size(), List.copyOf(metrics)));
    }
    return new RunSummary(
        options.label(),
        options.command(),
        "environment.json",
        POLICY,
        List.copyOf(attempts),
        List.copyOf(variants));
  }

  private static Metric metric(String name, String unit, List<Long> values) {
    return new Metric(
        name,
        unit,
        Statistics.median(values),
        Statistics.range(values).getFirst(),
        Statistics.range(values).getLast());
  }

  /** One retained attempt in the order it ran. */
  record Attempt(
      int index, String variant, String status, String reason, Statistics.Summary client) {}

  /** Median and inclusive range of one metric across completed trials. */
  record Metric(String name, String unit, long median, long min, long max) {}

  /** Per-variant summary computed from completed trials only. */
  record VariantSummary(String variant, int completedTrials, List<Metric> metrics) {}
}
