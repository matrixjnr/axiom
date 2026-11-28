package com.jsgalactic.axiom.benchmark.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.jsgalactic.axiom.benchmark.server.CorrectnessGates.GateResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EvidenceWriterTest {
  @TempDir Path temp;

  @Test
  void writesDeterministicSamplesTrialAndSummary() throws Exception {
    var samples =
        List.of(new Sample(1, 0, 100, 200, null), new Sample(2, 1, 200, -1, "IOException, bad"));
    var client = Statistics.from(samples, 0, 2, 0, 0, 1, false);
    var trial =
        new Trial(
            1,
            "smoke",
            Variant.PLAIN,
            "completed",
            null,
            Map.of("offeredRatePerSecond", "40"),
            List.of(new GateResult("status", true, "200", "200")),
            client,
            null,
            null,
            "trial-01-plain-samples.csv");
    Options options =
        Options.parse(
            new String[] {
              "--label", "smoke", "--order", "A", "--rate", "40", "--out", temp.toString()
            });
    Path first = temp.resolve("first");
    Path second = temp.resolve("second");

    for (Path directory : List.of(first, second)) {
      EvidenceWriter.writeSamples(directory.resolve(trial.samplesFile()), samples);
      EvidenceWriter.writeTrial(directory, trial);
      EvidenceWriter.writeSummary(directory, RunSummary.from(options, List.of(trial)));
    }

    for (String name :
        List.of("trial-01-plain-samples.csv", "trial-01-plain.json", "summary.json")) {
      assertThat(Files.readString(first.resolve(name)))
          .isEqualTo(Files.readString(second.resolve(name)));
    }
    String csv = Files.readString(first.resolve("trial-01-plain-samples.csv"));
    assertThat(csv)
        .startsWith("sequence,offsetNanos,latencyMicros,status,error\n")
        .contains("\"IOException, bad\"");
    assertThat(Files.readString(first.resolve("summary.json")))
        .contains("No performance claim")
        .contains("\"completedTrials\":1");
  }

  @Test
  void retainsFailedAttemptsWithTheirReason() throws Exception {
    var failed =
        new Trial(
            2,
            "smoke",
            Variant.JSON,
            "failed",
            "Correctness gate 'status' failed",
            Map.of(),
            List.of(new GateResult("status", false, "200", "500")),
            null,
            null,
            null,
            null);
    Options options = Options.parse(new String[] {"--rate", "40", "--out", temp.toString()});
    Path directory = temp.resolve("failed");

    EvidenceWriter.writeTrial(directory, failed);
    EvidenceWriter.writeSummary(directory, RunSummary.from(options, List.of(failed)));

    assertThat(Files.readString(directory.resolve("trial-02-json.json")))
        .contains("\"status\":\"failed\"")
        .contains("Correctness gate 'status' failed");
    assertThat(Files.readString(directory.resolve("summary.json")))
        .contains("\"status\":\"failed\"")
        .doesNotContain("\"completedTrials\"");
  }
}
