package com.jsgalactic.axiom.benchmark.server;

import com.jsgalactic.axiom.application.Application;
import com.jsgalactic.axiom.benchmark.server.CorrectnessGates.GateFailure;
import com.jsgalactic.axiom.benchmark.server.CorrectnessGates.GateResult;
import com.jsgalactic.axiom.lifecycle.Server;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Runs one variant: start the server, pass gates, drive the workload and retain evidence. */
final class TrialRunner {
  private TrialRunner() {}

  /**
   * Runs one attempt and always returns a record, including a failed attempt with its reason.
   *
   * @param options validated harness options
   * @param variant variant to run
   * @param index one-based position in the paired order
   * @param label run label
   * @return the retained trial
   */
  static Trial run(Options options, Variant variant, int index, String label) {
    String samplesFile = String.format("trial-%02d-%s-samples.csv", index, variant.id());
    Map<String, String> settings = settings(options);
    Application app = null;
    Server server = null;
    try {
      URI base;
      if (options.url() == null) {
        app = variant.createApplication();
        server = app.listen(options.port());
        base = URI.create("http://127.0.0.1:" + server.localAddress().getPort());
      } else {
        base = options.url();
      }
      List<GateResult> gates = CorrectnessGates.run(new HttpGateClient(base), variant);
      Environment.Resources before = Environment.resources();
      LoadGenerator.Result result = LoadGenerator.run(base, variant, options);
      Environment.Resources after = Environment.resources();
      EvidenceWriter.writeSamples(options.out().resolve(samplesFile), result.samples());
      Statistics.Summary client =
          Statistics.from(
              result.samples(),
              result.warmupCompleted(),
              result.scheduled(),
              result.overruns(),
              result.saturationRejections(),
              result.peakInFlight(),
              result.interrupted());
      String status = result.interrupted() ? "interrupted" : "completed";
      String reason =
          result.interrupted() ? "Client interrupted or timed out while draining" : null;
      return new Trial(
          index,
          label,
          variant,
          status,
          reason,
          settings,
          gates,
          client,
          before,
          after,
          samplesFile);
    } catch (GateFailure e) {
      return failure(index, label, variant, settings, e.results(), e.getMessage());
    } catch (Exception e) {
      String message = e.getClass().getSimpleName();
      if (e.getMessage() != null) {
        message += ": " + e.getMessage().replace('\n', ' ');
      }
      return failure(index, label, variant, settings, List.of(), message);
    } finally {
      if (server != null) {
        server.close();
      }
      if (app != null) {
        app.close();
      }
    }
  }

  private static Trial failure(
      int index,
      String label,
      Variant variant,
      Map<String, String> settings,
      List<GateResult> gates,
      String reason) {
    return new Trial(
        index, label, variant, "failed", reason, settings, gates, null, null, null, null);
  }

  private static Map<String, String> settings(Options options) {
    Map<String, String> values = new LinkedHashMap<>();
    values.put(
        "target", options.url() == null ? "in-process Axiom listener" : options.url().toString());
    values.put("port", Integer.toString(options.port()));
    values.put("offeredRatePerSecond", Integer.toString(options.rate()));
    values.put("connections", Integer.toString(options.connections()));
    values.put("warmup", options.warmup().toString());
    values.put("duration", options.duration().toString());
    values.put("requestTimeout", options.timeoutMillis() + "ms");
    values.put("order", options.orderSpec());
    return Map.copyOf(values);
  }
}
