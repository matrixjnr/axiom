# Server benchmark harness

This module contains the reproducible external HTTP harness described in the
[server benchmark report](../../docs/reports/server-benchmark-report.md) and the
[protocol](../../docs/server-benchmark-protocol.md). It starts an Axiom application as the server
under test and drives it with a fixed offered rate using `HttpClient` on virtual threads. There
are no third-party dependencies; `check` compiles and tests the harness but never starts a
listener or takes a timing observation.

```sh
./gradlew :benchmarks:server:serverBenchmarkSmoke
./gradlew :benchmarks:server:serverBenchmark
```

Both tasks are explicit and are never part of `check`. The smoke task is short and deterministic;
it is an evidence-format check, not a measurement. The full task runs the balanced
`AB,BA,BA,AB` schedule. Gradle properties override its settings (`benchmarkOrder`,
`benchmarkRate`, `benchmarkConnections`, `benchmarkWarmup`, `benchmarkDuration`,
`benchmarkOutputDir`, `benchmarkUrl`, `benchmarkPort`, `benchmarkLabel`).

The harness also has a `main` and can be run directly:

```sh
java -cp <runtime classpath> com.jsgalactic.axiom.benchmark.server.Main \
  --rate 40 --connections 4 --warmup 0ms --duration 400ms \
  --order AB --out reports/server-benchmark/smoke --label smoke
```

`--help` prints the full option list. `--url` targets an already running server in a single-variant
run; paired trials always start fresh in-process Axiom servers.

Every trial first passes correctness gates for status, body bytes, headers, keep-alive reuse, HEAD,
a malformed path and an unacceptable `Accept` header. A mismatch stops the run and is retained
with its reason. Measured samples, host and runtime facts, process counters, attempts and a
machine-readable summary are written to the output directory as JSON/CSV text. See the report for
the workload contract, counter scopes and retention rules. **No performance claim is made from
shared-hardware output.**
