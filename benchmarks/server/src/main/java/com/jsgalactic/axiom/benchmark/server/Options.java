package com.jsgalactic.axiom.benchmark.server;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Parsed command line of the server benchmark harness. */
record Options(
    URI url,
    int port,
    int rate,
    int connections,
    Duration warmup,
    Duration duration,
    int timeoutMillis,
    Variant workload,
    List<Variant> order,
    String orderSpec,
    Path out,
    String label,
    boolean help,
    String command) {

  private static final Pattern DURATION = Pattern.compile("^(\\d+)(ms|s|m)$");

  /**
   * Parses and validates command-line arguments.
   *
   * @param args raw arguments, in any order
   * @return validated options with a canonical command string
   * @throws IllegalArgumentException if an option is missing, malformed or out of range
   */
  static Options parse(String[] args) {
    URI url = null;
    int port = 0;
    int rate = 0;
    int connections = 16;
    Duration warmup = Duration.ZERO;
    Duration duration = Duration.ofSeconds(10);
    int timeoutMillis = 10_000;
    Variant workload = Variant.PLAIN;
    boolean workloadGiven = false;
    boolean orderGiven = false;
    List<Variant> order = List.of();
    String orderSpec = null;
    Path out = null;
    String label = "run";
    boolean help = false;

    for (int i = 0; i < args.length; i++) {
      String key = args[i];
      switch (key) {
        case "--help", "-h" -> help = true;
        case "--url" -> url = URI.create(value(args, ++i, key));
        case "--port" -> port = integer(value(args, ++i, key), key);
        case "--rate" -> rate = integer(value(args, ++i, key), key);
        case "--connections" -> connections = integer(value(args, ++i, key), key);
        case "--warmup" -> warmup = duration(value(args, ++i, key), key);
        case "--duration" -> duration = duration(value(args, ++i, key), key);
        case "--timeout" -> {
          Duration parsed = duration(value(args, ++i, key), key);
          timeoutMillis = Math.toIntExact(parsed.toMillis());
        }
        case "--workload" -> {
          workload = Variant.from(value(args, ++i, key));
          workloadGiven = true;
        }
        case "--order" -> {
          orderSpec = value(args, ++i, key);
          order = TrialOrder.parse(orderSpec);
          orderGiven = true;
        }
        case "--out" -> out = Path.of(value(args, ++i, key));
        case "--label" -> label = value(args, ++i, key);
        default -> throw new IllegalArgumentException("Unknown option: " + key);
      }
    }
    if (help) {
      return new Options(
          url,
          port,
          rate,
          connections,
          warmup,
          duration,
          timeoutMillis,
          workload,
          order,
          orderSpec,
          out,
          label,
          true,
          "java ... --help");
    }
    if (rate <= 0) {
      throw new IllegalArgumentException("--rate must be a positive requests-per-second value");
    }
    if (connections <= 0) {
      throw new IllegalArgumentException("--connections must be positive");
    }
    if (port < 0 || port > 65535) {
      throw new IllegalArgumentException("--port must be between 0 and 65535");
    }
    if (warmup.isNegative() || duration.isZero() || duration.isNegative() || timeoutMillis <= 0) {
      throw new IllegalArgumentException(
          "--warmup must be non-negative; --duration and --timeout " + "must be positive");
    }
    if (out == null || out.toString().isBlank()) {
      throw new IllegalArgumentException("--out is required");
    }
    if (!orderGiven) {
      orderSpec = workloadGiven ? workload.id() : TrialOrder.DEFAULT;
      order = workloadGiven ? List.of(workload) : TrialOrder.parse(orderSpec);
    }
    if (url != null && order.size() > 1) {
      throw new IllegalArgumentException(
          "Paired trials need an in-process Axiom server; omit --url");
    }
    if (url != null && !"http".equalsIgnoreCase(url.getScheme())) {
      throw new IllegalArgumentException("--url must be an http URL");
    }
    String command =
        canonical(
            url,
            port,
            rate,
            connections,
            warmup,
            duration,
            timeoutMillis,
            workload,
            orderSpec,
            out,
            label);
    return new Options(
        url,
        port,
        rate,
        connections,
        warmup,
        duration,
        timeoutMillis,
        workload,
        order,
        orderSpec,
        out,
        label,
        false,
        command);
  }

  /**
   * Returns the usage text describing every accepted option.
   *
   * @return usage text
   */
  static String usage() {
    return String.join(
        System.lineSeparator(),
        "Usage: Main --rate N --out DIR [options]",
        "  --url URL          external target; disables in-process variants and paired trials",
        "  --port N           in-process listener port, 0 allocates an ephemeral port (default 0)",
        "  --rate N           offered requests per second (required, fixed rate)",
        "  --connections N    maximum concurrent in-flight requests (default 16)",
        "  --warmup D         warmup duration, e.g. 0ms or 2s (default 0ms)",
        "  --duration D       measurement duration, e.g. 400ms or 30s (default 10s)",
        "  --timeout D        per-request timeout (default 10s)",
        "  --workload plain|json    single variant when --order is absent (default plain)",
        "  --order SPEC       paired order such as AB,BA,BA,AB (default AB,BA,BA,AB when no "
            + "--workload is given)",
        "  --out DIR          evidence output directory (required)",
        "  --label TEXT       evidence label, e.g. smoke (default run)",
        "  --help             print this text");
  }

  private static String canonical(
      URI url,
      int port,
      int rate,
      int connections,
      Duration warmup,
      Duration duration,
      int timeoutMillis,
      Variant workload,
      String orderSpec,
      Path out,
      String label) {
    var parts = new ArrayList<String>();
    if (url != null) {
      parts.add("--url " + url);
    }
    parts.add("--port " + port);
    parts.add("--rate " + rate);
    parts.add("--connections " + connections);
    parts.add("--warmup " + warmup);
    parts.add("--duration " + duration);
    parts.add("--timeout " + timeoutMillis + "ms");
    parts.add("--workload " + workload.id());
    parts.add("--order " + orderSpec);
    parts.add("--out " + out);
    parts.add("--label " + label);
    return String.join(" ", parts);
  }

  private static String value(String[] args, int index, String key) {
    if (index >= args.length) {
      throw new IllegalArgumentException("Missing value for " + key);
    }
    return args[index];
  }

  private static int integer(String text, String key) {
    try {
      return Integer.parseInt(text);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(key + " needs an integer, got: " + text, e);
    }
  }

  private static Duration duration(String text, String key) {
    var matcher = DURATION.matcher(text);
    if (!matcher.matches()) {
      throw new IllegalArgumentException(key + " needs a duration like 500ms, 2s or 1m: " + text);
    }
    long amount = Long.parseLong(matcher.group(1));
    return switch (matcher.group(2)) {
      case "ms" -> Duration.ofMillis(amount);
      case "s" -> Duration.ofSeconds(amount);
      default -> Duration.ofMinutes(amount);
    };
  }
}
