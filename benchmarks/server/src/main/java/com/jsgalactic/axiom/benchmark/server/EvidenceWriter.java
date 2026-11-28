package com.jsgalactic.axiom.benchmark.server;

import com.jsgalactic.axiom.benchmark.server.CorrectnessGates.GateResult;
import com.jsgalactic.axiom.benchmark.server.Environment.GcSnapshot;
import com.jsgalactic.axiom.benchmark.server.Environment.HostFacts;
import com.jsgalactic.axiom.benchmark.server.Environment.Resources;
import com.jsgalactic.axiom.benchmark.server.RunSummary.Attempt;
import com.jsgalactic.axiom.benchmark.server.RunSummary.Metric;
import com.jsgalactic.axiom.benchmark.server.RunSummary.VariantSummary;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Writes small, deterministic text evidence files outside generated build output. */
final class EvidenceWriter {
  private EvidenceWriter() {}

  /**
   * Writes host and runtime facts once per run.
   *
   * @param directory output directory, created if absent
   * @param facts captured host facts
   * @param resources process resource snapshot captured before timing
   * @throws IOException if the file cannot be written
   */
  static void writeEnvironment(Path directory, HostFacts facts, Resources resources)
      throws IOException {
    Files.createDirectories(directory);
    String text =
        Json.object(
                Json.text("capturePhase", "before timing"),
                Json.text("osName", facts.osName()),
                Json.text("osVersion", facts.osVersion()),
                Json.text("osArch", facts.osArch()),
                Json.text("jmxArch", facts.jmxArch()),
                Json.number("logicalProcessors", facts.processors()),
                Json.text("cpuModel", facts.cpuModel()),
                Json.text("cpuModelSource", facts.cpuModelSource()),
                Json.text("javaVersion", facts.javaVersion()),
                Json.text("javaVendor", facts.javaVendor()),
                Json.text("javaHome", facts.javaHome()),
                Json.text("vmName", facts.vmName()),
                Json.text("vmVersion", facts.vmVersion()),
                Json.field("jvmArguments", strings(facts.jvmArguments())),
                Json.field("heapArguments", strings(facts.heapArguments())),
                Json.field("gcArguments", strings(facts.gcArguments())),
                Json.field("collectorNames", strings(facts.collectorNames())),
                Json.text("commitSha", facts.commitSha()),
                Json.flag("cleanTree", facts.cleanTree()),
                Json.text("repositoryRoot", facts.repositoryRoot()),
                Json.text("fullCommand", facts.fullCommand()),
                Json.field("rawArguments", strings(facts.rawArguments())),
                Json.field("notes", strings(facts.notes())),
                Json.field("resourcesBeforeTiming", resourcesJson(resources)))
            + System.lineSeparator();
    Files.writeString(directory.resolve("environment.json"), text, StandardCharsets.UTF_8);
  }

  /**
   * Writes the raw per-request samples of one trial as CSV.
   *
   * @param path destination file
   * @param samples retained samples in request order
   * @throws IOException if the file cannot be written
   */
  static void writeSamples(Path path, List<Sample> samples) throws IOException {
    var lines = new StringBuilder("sequence,offsetNanos,latencyMicros,status,error\n");
    for (Sample sample : samples) {
      lines
          .append(sample.sequence())
          .append(',')
          .append(sample.offsetNanos())
          .append(',')
          .append(sample.latencyMicros())
          .append(',')
          .append(sample.status())
          .append(',')
          .append(csv(sample.error()))
          .append('\n');
    }
    Files.createDirectories(path.getParent());
    Files.writeString(path, lines.toString(), StandardCharsets.UTF_8);
  }

  /**
   * Writes one trial record.
   *
   * @param directory output directory
   * @param trial retained trial
   * @throws IOException if the file cannot be written
   */
  static void writeTrial(Path directory, Trial trial) throws IOException {
    Files.createDirectories(directory);
    String name = String.format("trial-%02d-%s.json", trial.index(), trial.variant().id());
    String text =
        Json.object(
                Json.number("index", trial.index()),
                Json.text("label", trial.label()),
                Json.text("variant", trial.variant().id()),
                Json.text("status", trial.status()),
                Json.text("reason", trial.reason()),
                Json.field("settings", Json.stringMap(trial.settings())),
                Json.field(
                    "gates",
                    Json.array(trial.gates().stream().map(EvidenceWriter::gateJson).toList())),
                Json.field("client", trial.client() == null ? "null" : clientJson(trial.client())),
                Json.field(
                    "resourcesBefore",
                    trial.before() == null ? "null" : resourcesJson(trial.before())),
                Json.field(
                    "resourcesAfter",
                    trial.after() == null ? "null" : resourcesJson(trial.after())),
                Json.text("samplesFile", trial.samplesFile()))
            + System.lineSeparator();
    Files.writeString(directory.resolve(name), text, StandardCharsets.UTF_8);
  }

  /**
   * Writes the machine-readable run summary.
   *
   * @param directory output directory
   * @param summary summary built from retained trials
   * @throws IOException if the file cannot be written
   */
  static void writeSummary(Path directory, RunSummary summary) throws IOException {
    Files.createDirectories(directory);
    String text =
        Json.object(
                Json.text("label", summary.label()),
                Json.text("command", summary.command()),
                Json.text("environmentFile", summary.environmentFile()),
                Json.text("notice", summary.notice()),
                Json.field(
                    "attempts",
                    Json.array(
                        summary.attempts().stream().map(EvidenceWriter::attemptJson).toList())),
                Json.field(
                    "variants",
                    Json.array(
                        summary.variants().stream().map(EvidenceWriter::variantJson).toList())))
            + System.lineSeparator();
    Files.writeString(directory.resolve("summary.json"), text, StandardCharsets.UTF_8);
  }

  private static String gateJson(GateResult gate) {
    return Json.object(
        Json.text("name", gate.name()),
        Json.flag("passed", gate.passed()),
        Json.text("expected", gate.expected()),
        Json.text("actual", gate.actual()));
  }

  private static String clientJson(Statistics.Summary client) {
    return Json.object(
        Json.number("completed", client.completed()),
        Json.number("warmupCompleted", client.warmupCompleted()),
        Json.number("scheduled", client.scheduled()),
        Json.number("unexpectedErrors", client.unexpectedErrors()),
        Json.number("p50Micros", client.p50Micros()),
        Json.number("p95Micros", client.p95Micros()),
        Json.number("p99Micros", client.p99Micros()),
        Json.number("maxMicros", client.maxMicros()),
        Json.number("overruns", client.overruns()),
        Json.number("saturationRejections", client.saturationRejections()),
        Json.number("peakInFlight", client.peakInFlight()),
        Json.flag("saturated", client.saturated()),
        Json.flag("interrupted", client.interrupted()));
  }

  private static String resourcesJson(Resources resources) {
    var gc = new ArrayList<String>();
    for (GcSnapshot snapshot : resources.gc()) {
      gc.add(
          Json.object(
              Json.text("name", snapshot.name()),
              Json.number("count", snapshot.count()),
              Json.number("timeMillis", snapshot.timeMillis())));
    }
    return Json.object(
        Json.number("processCpuTimeNanos", resources.processCpuTimeNanos()),
        Json.field("processCpuLoad", Double.toString(resources.processCpuLoad())),
        Json.number("committedVirtualMemoryBytes", resources.committedVirtualMemoryBytes()),
        Json.field(
            "rssBytes",
            resources.rssBytes() == null ? "null" : Long.toString(resources.rssBytes())),
        Json.text("rssSource", resources.rssSource()),
        Json.number("totalPhysicalMemoryBytes", resources.totalPhysicalMemoryBytes()),
        Json.number("freePhysicalMemoryBytes", resources.freePhysicalMemoryBytes()),
        Json.field("gc", Json.array(gc)),
        Json.text("scope", resources.scope()));
  }

  private static String attemptJson(Attempt attempt) {
    return Json.object(
        Json.number("index", attempt.index()),
        Json.text("variant", attempt.variant()),
        Json.text("status", attempt.status()),
        Json.text("reason", attempt.reason()),
        Json.field("client", attempt.client() == null ? "null" : clientJson(attempt.client())));
  }

  private static String variantJson(VariantSummary variant) {
    var metrics = new ArrayList<String>();
    for (Metric metric : variant.metrics()) {
      metrics.add(
          Json.object(
              Json.text("name", metric.name()),
              Json.text("unit", metric.unit()),
              Json.number("median", metric.median()),
              Json.number("min", metric.min()),
              Json.number("max", metric.max())));
    }
    return Json.object(
        Json.text("variant", variant.variant()),
        Json.number("completedTrials", variant.completedTrials()),
        Json.field("metrics", Json.array(metrics)));
  }

  private static String strings(List<String> values) {
    return Json.array(values.stream().map(Json::quote).toList());
  }

  private static String csv(String value) {
    if (value == null) {
      return "";
    }
    if (value.contains(",") || value.contains("\"") || value.contains("\n")) {
      return "\"" + value.replace("\"", "\"\"") + "\"";
    }
    return value;
  }
}
