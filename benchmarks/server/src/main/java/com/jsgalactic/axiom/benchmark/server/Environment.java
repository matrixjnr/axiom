package com.jsgalactic.axiom.benchmark.server;

import com.sun.management.OperatingSystemMXBean;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Captures host, runtime and process-resource facts alongside each retained run. */
final class Environment {
  private Environment() {}

  /**
   * Captures facts that do not change within a run.
   *
   * @param rawArguments arguments exactly as passed to the harness
   * @param command canonical command reconstructed from validated options
   * @return captured facts, with nulls and notes where the platform exposes no value
   */
  static HostFacts capture(String[] rawArguments, String command) {
    var osBean = ManagementFactory.getOperatingSystemMXBean();
    RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
    List<String> arguments = List.copyOf(runtime.getInputArguments());
    var heap = new ArrayList<String>();
    var gcFlags = new ArrayList<String>();
    for (String argument : arguments) {
      if (argument.startsWith("-Xms")
          || argument.startsWith("-Xmx")
          || argument.contains("HeapSize")
          || argument.contains("Heap")) {
        heap.add(argument);
      }
      if (argument.contains("GC") || argument.contains("Use")) {
        gcFlags.add(argument);
      }
    }
    var collectors = new ArrayList<String>();
    for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
      collectors.add(bean.getName());
    }

    var notes = new ArrayList<String>();
    String cpuModel = System.getenv("PROCESSOR_IDENTIFIER");
    String cpuModelSource = "PROCESSOR_IDENTIFIER";
    if (cpuModel == null || cpuModel.isBlank()) {
      cpuModelSource = "/proc/cpuinfo model name";
      cpuModel = linuxCpuModel(notes);
    }

    Path root = findRepositoryRoot(notes);
    String commit = null;
    String status = null;
    if (root != null) {
      commit = git(root, notes, "rev-parse", "HEAD");
      status = git(root, notes, "status", "--porcelain", "--untracked-files=no");
    }
    boolean cleanTree = status != null && status.isBlank();
    return new HostFacts(
        System.getProperty("os.name"),
        System.getProperty("os.version"),
        System.getProperty("os.arch"),
        osBean.getArch(),
        osBean.getAvailableProcessors(),
        cpuModel,
        cpuModelSource,
        System.getProperty("java.version"),
        System.getProperty("java.vendor"),
        System.getProperty("java.home"),
        System.getProperty("java.vm.name"),
        System.getProperty("java.vm.version"),
        arguments,
        List.copyOf(heap),
        List.copyOf(gcFlags),
        List.copyOf(collectors),
        commit,
        cleanTree,
        root == null ? null : root.toString(),
        command,
        List.of(rawArguments),
        List.copyOf(notes));
  }

  /**
   * Captures process CPU, memory and garbage-collection counters from platform MXBeans.
   *
   * @return a snapshot with an explicit description of what each counter covers
   */
  static Resources resources() {
    var bean = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    var gc = new ArrayList<GcSnapshot>();
    for (GarbageCollectorMXBean collector : ManagementFactory.getGarbageCollectorMXBeans()) {
      gc.add(
          new GcSnapshot(
              collector.getName(), collector.getCollectionCount(), collector.getCollectionTime()));
    }
    RssReading reading = rssReading();
    String scope =
        "processCpuTimeNanos and processCpuLoad come from com.sun.management.OperatingSystemMXBean "
            + "and cover this whole JVM, which hosts both the in-process Axiom server and the "
            + "load generator; they are not server-only counters. committedVirtualMemoryBytes is "
            + "the address space guaranteed to this JVM, not resident memory. rssBytes is the "
            + "resident set of this same JVM (server and load generator in one process), read "
            + "from /proc/self/status on Linux and from Windows WorkingSet64 via PowerShell on "
            + "Windows; it is null where neither source is available. "
            + "total/freePhysicalMemoryBytes are host-wide. gc counts and milliseconds are "
            + "cumulative per HotSpot collector bean for this JVM and include warmup.";
    return new Resources(
        bean.getProcessCpuTime(),
        bean.getProcessCpuLoad(),
        bean.getCommittedVirtualMemorySize(),
        reading.bytes(),
        reading.source(),
        bean.getTotalMemorySize(),
        bean.getFreeMemorySize(),
        List.copyOf(gc),
        scope);
  }

  /**
   * Reads the resident set of this JVM from the platform's RSS source.
   *
   * <p>Prefers the Linux proc status file when it is readable; on Windows it runs PowerShell for
   * the current process's {@code WorkingSet64}. Neither path fails the capture: an unreadable file,
   * a missing or failing PowerShell, a timeout or an unparsable answer yields null bytes with a
   * source string that explains the absence.
   */
  private static RssReading rssReading() {
    Path status = Path.of("/proc/self/status");
    if (Files.isReadable(status)) {
      try {
        for (String line : Files.readAllLines(status, StandardCharsets.UTF_8)) {
          if (line.startsWith("VmRSS:")) {
            String[] fields = line.trim().split("\\s+");
            return new RssReading(Long.parseLong(fields[1]) * 1024, "/proc/self/status VmRSS");
          }
        }
      } catch (IOException | NumberFormatException e) {
        return new RssReading(
            null, "unavailable: /proc/self/status " + e.getClass().getSimpleName());
      }
      return new RssReading(null, "unavailable: /proc/self/status has no VmRSS line");
    }
    if (isWindows()) {
      return windowsRss();
    }
    return new RssReading(null, "unavailable: /proc/self/status is not readable on this platform");
  }

  /**
   * Parses the decimal byte count printed by PowerShell's {@code WorkingSet64}.
   *
   * <p>Surrounding whitespace and line endings are ignored. The whole remaining text must be a
   * non-negative decimal {@code long}; otherwise null is returned. This method never starts a
   * process, so every invalid shape can be checked without PowerShell.
   */
  static Long parseWorkingSet(String output) {
    if (output == null) {
      return null;
    }
    String value = output.trim();
    if (value.isEmpty()) {
      return null;
    }
    try {
      long bytes = Long.parseLong(value);
      return bytes < 0 ? null : bytes;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /**
   * Asks PowerShell for this JVM's {@code WorkingSet64} and records the command used.
   *
   * <p>The query is bounded to five seconds and its error stream is merged into its output. On
   * success the source is the exact command; on any failure or timeout the bytes are null and the
   * source names the command and the failure.
   */
  private static RssReading windowsRss() {
    String command = "(Get-Process -Id " + ProcessHandle.current().pid() + ").WorkingSet64";
    var builder =
        new ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-Command", command)
            .redirectErrorStream(true);
    try {
      Process process = builder.start();
      if (!process.waitFor(5, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        return new RssReading(null, "unavailable: PowerShell timed out: " + command);
      }
      String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      if (process.exitValue() != 0) {
        return new RssReading(
            null, "unavailable: PowerShell exited " + process.exitValue() + ": " + command);
      }
      Long bytes = parseWorkingSet(output);
      if (bytes == null) {
        return new RssReading(
            null, "unavailable: PowerShell returned no numeric byte count: " + command);
      }
      return new RssReading(bytes, command);
    } catch (IOException e) {
      return new RssReading(
          null,
          "unavailable: PowerShell failed with " + e.getClass().getSimpleName() + ": " + command);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new RssReading(null, "unavailable: PowerShell was interrupted: " + command);
    }
  }

  /** Whether this JVM runs on Windows, where {@code /proc} is not an RSS source. */
  private static boolean isWindows() {
    return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
  }

  /** The RSS value and the command or reason retained beside it. */
  private record RssReading(Long bytes, String source) {}

  private static String linuxCpuModel(List<String> notes) {
    Path cpuinfo = Path.of("/proc/cpuinfo");
    if (!Files.isReadable(cpuinfo)) {
      notes.add("CPU model is unavailable through JDK system properties on this platform.");
      return null;
    }
    try {
      for (String line : Files.readAllLines(cpuinfo, StandardCharsets.UTF_8)) {
        if (line.startsWith("model name")) {
          return line.substring(line.indexOf(':') + 1).trim();
        }
      }
    } catch (IOException e) {
      notes.add("Reading /proc/cpuinfo failed: " + e.getClass().getSimpleName());
    }
    return null;
  }

  private static Path findRepositoryRoot(List<String> notes) {
    Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
    for (int i = 0; i < 8 && current != null; i++) {
      if (Files.exists(current.resolve(".git"))) {
        return current;
      }
      current = current.getParent();
    }
    notes.add("No .git directory found above user.dir; commit and clean-tree checks were skipped.");
    return null;
  }

  private static String git(Path root, List<String> notes, String... arguments) {
    var command = new ArrayList<String>();
    command.add("git");
    command.add("-C");
    command.add(root.toString());
    command.addAll(List.of(arguments));
    try {
      var process = new ProcessBuilder(command).redirectErrorStream(true).start();
      String output =
          new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
      if (!process.waitFor(5, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        notes.add("git " + String.join(" ", arguments) + " timed out.");
        return null;
      }
      if (process.exitValue() != 0) {
        notes.add("git " + String.join(" ", arguments) + " exited " + process.exitValue() + ".");
        return null;
      }
      return output;
    } catch (IOException e) {
      notes.add("git " + String.join(" ", arguments) + " failed: " + e.getClass().getSimpleName());
      return null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      notes.add("git " + String.join(" ", arguments) + " was interrupted.");
      return null;
    }
  }

  /**
   * Runtime and source facts retained once per run.
   *
   * @param osName operating system name
   * @param osVersion operating system version
   * @param osArch operating system architecture property
   * @param jmxArch architecture reported by the operating system MXBean
   * @param processors logical processor count
   * @param cpuModel CPU model where the platform exposes one, otherwise null
   * @param cpuModelSource source of the CPU model value
   * @param javaVersion JDK version
   * @param javaVendor JDK vendor
   * @param javaHome JDK home
   * @param vmName virtual machine name
   * @param vmVersion virtual machine version
   * @param jvmArguments all JVM input arguments
   * @param heapArguments heap-related JVM arguments
   * @param gcArguments collector-related JVM arguments
   * @param collectorNames names of the available garbage collector beans
   * @param commitSha source commit, or null if git was unavailable
   * @param cleanTree whether no tracked file was modified at capture time
   * @param repositoryRoot repository root used for git queries
   * @param fullCommand canonical command reconstructed from validated options
   * @param rawArguments arguments exactly as passed
   * @param notes explanations of unavailable facts
   */
  record HostFacts(
      String osName,
      String osVersion,
      String osArch,
      String jmxArch,
      int processors,
      String cpuModel,
      String cpuModelSource,
      String javaVersion,
      String javaVendor,
      String javaHome,
      String vmName,
      String vmVersion,
      List<String> jvmArguments,
      List<String> heapArguments,
      List<String> gcArguments,
      List<String> collectorNames,
      String commitSha,
      boolean cleanTree,
      String repositoryRoot,
      String fullCommand,
      List<String> rawArguments,
      List<String> notes) {}

  /**
   * One process-resource snapshot with its scope.
   *
   * @param processCpuTimeNanos cumulative process CPU time in nanoseconds
   * @param processCpuLoad process CPU load reported by the MXBean, or a negative value if unknown
   * @param committedVirtualMemoryBytes committed virtual memory of the process
   * @param rssBytes resident set size in bytes, or null if unavailable
   * @param rssSource where RSS came from, or why it is absent
   * @param totalPhysicalMemoryBytes host physical memory
   * @param freePhysicalMemoryBytes host free physical memory at capture time
   * @param gc per-collector cumulative counts and times
   * @param scope note describing what each counter covers
   */
  record Resources(
      long processCpuTimeNanos,
      double processCpuLoad,
      long committedVirtualMemoryBytes,
      Long rssBytes,
      String rssSource,
      long totalPhysicalMemoryBytes,
      long freePhysicalMemoryBytes,
      List<GcSnapshot> gc,
      String scope) {}

  /**
   * One garbage collector's cumulative counters.
   *
   * @param name collector bean name
   * @param count cumulative collection count
   * @param timeMillis cumulative collection time in milliseconds
   */
  record GcSnapshot(String name, long count, long timeMillis) {}
}
