package com.jsgalactic.axiom.benchmark.server;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Parses and renders the balanced paired-trial schedule. */
final class TrialOrder {
  /** The default four-block order for two variants. */
  static final String DEFAULT = "AB,BA,BA,AB";

  private TrialOrder() {}

  /**
   * Parses a comma-separated list of blocks, each containing only A and B.
   *
   * @param text schedule such as {@code AB,BA,BA,AB}, {@code A} or {@code B}
   * @return the variants in the order they must run
   * @throws IllegalArgumentException if the schedule is empty or contains another character
   */
  static List<Variant> parse(String text) {
    String trimmed = text.trim();
    if (trimmed.isEmpty()) {
      throw new IllegalArgumentException("--order must not be empty");
    }
    var result = new ArrayList<Variant>();
    for (String block : trimmed.split(",")) {
      String part = block.trim().toUpperCase(Locale.ROOT);
      if (part.isEmpty()) {
        throw new IllegalArgumentException("Empty block in --order: " + text);
      }
      for (int i = 0; i < part.length(); i++) {
        char c = part.charAt(i);
        if (c != 'A' && c != 'B') {
          throw new IllegalArgumentException("--order blocks may contain only A and B: " + text);
        }
        result.add(c == 'A' ? Variant.PLAIN : Variant.JSON);
      }
    }
    return List.copyOf(result);
  }

  /**
   * Renders a schedule in the compact form used by the command line and evidence.
   *
   * @param order variants to render
   * @return compact schedule, for example {@code AB,BA}
   */
  static String render(List<Variant> order) {
    var text = new StringBuilder();
    for (Variant variant : order) {
      text.append(variant == Variant.PLAIN ? 'A' : 'B');
    }
    return text.toString();
  }
}
