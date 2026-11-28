package com.jsgalactic.axiom.benchmark.server;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Locale;

/** Entry point for the controlled server benchmark harness. */
public final class Main {
  private Main() {}

  /**
   * Runs the configured schedule and writes raw evidence.
   *
   * @param args command-line arguments; {@code --help} prints usage
   */
  public static void main(String[] args) {
    int status = execute(args);
    if (status != 0) {
      System.exit(status);
    }
  }

  private static int execute(String[] args) {
    Options options;
    try {
      options = Options.parse(args);
    } catch (IllegalArgumentException e) {
      System.err.println(e.getMessage());
      System.err.println(Options.usage());
      return 2;
    }
    if (options.help()) {
      System.out.println(Options.usage());
      return 0;
    }
    try {
      Files.createDirectories(options.out());
      EvidenceWriter.writeEnvironment(
          options.out(), Environment.capture(args, options.command()), Environment.resources());
      var trials = new ArrayList<Trial>();
      boolean failed = false;
      for (int i = 0; i < options.order().size(); i++) {
        Variant variant = options.order().get(i);
        Trial trial = TrialRunner.run(options, variant, i + 1, options.label());
        EvidenceWriter.writeTrial(options.out(), trial);
        trials.add(trial);
        System.out.println(
            "Trial "
                + trial.index()
                + " "
                + variant.id()
                + ": "
                + trial.status()
                + (trial.reason() == null ? "" : " (" + trial.reason() + ")"));
        if (!"completed".equals(trial.status())) {
          failed = true;
          System.out.println("Stopping the schedule; the failed attempt is retained.");
          break;
        }
      }
      EvidenceWriter.writeSummary(options.out(), RunSummary.from(options, trials));
      System.out.println("Evidence written to " + options.out().toAbsolutePath());
      if (options.label().toLowerCase(Locale.ROOT).contains("smoke")) {
        System.out.println("Label 'smoke' marks an evidence-format check, not a measurement.");
      }
      System.out.println(RunSummary.POLICY);
      return failed ? 1 : 0;
    } catch (IOException e) {
      System.err.println("Cannot write evidence: " + e);
      return 1;
    }
  }
}
