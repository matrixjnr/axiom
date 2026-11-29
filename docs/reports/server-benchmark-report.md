---
title: Server benchmark report
parent: Operations
nav_order: 7
---

# Server benchmark report

This report makes the external HTTP benchmark protocol reproducible. The harness lives in
[`benchmarks/server`](../../benchmarks/server/README.md); it starts Axiom applications as the
servers under test and drives them with a constant offered rate from a JDK HttpClient on virtual
threads. It publishes **no performance numbers**: the protocol's policy is that output from a
shared or virtualized host is evidence that the harness ran, not evidence of capacity, a target,
a regression or a framework ranking. Nothing in this report or in the retained smoke evidence is a
performance claim. See the [server benchmark protocol](../server-benchmark-protocol.md) for the
acceptance criteria this harness implements.

## Pinned workload contract

Two in-repo Axiom configurations are the variants. No external framework, database or network
service is involved.

| Variant | Route | Handler work | Expected status | Expected body bytes | Expected `Content-Type` | Expected `X-Benchmark-Variant` |
| --- | --- | --- | --- | --- | --- | --- |
| A (`plain`) | `GET /plain` | literal route returning a fixed string | 200 | `benchmark-plain` | `text/plain; charset=utf-8` | `plain` |
| B (`json`) | `GET /json/42` | path capture plus `ctx.json(...)` through the installed Jackson codec | 200 | `{"id":"42","n":42}` | `application/json` | `json` |

The body is compared as bytes, not as a decoded string. The harness declares the contract in
`Variant`; a change to a handler body, header or codec output fails the correctness gate instead
of quietly changing the workload.

Correctness gates run **before** any timing observation, in this order, against every variant:

| Gate | Request | Expected |
| --- | --- | --- |
| `status` | `GET` the workload route | 200 |
| `bodyBytes` | the same response | exactly the bytes in the table above |
| `headers` | the same response | `Content-Type` and `X-Benchmark-Variant` exactly as above |
| `keepAliveReuse` | two sequential HTTP/1.1 requests on one raw socket | both answered on that socket |
| `head` | `HEAD` the workload route | 200, empty body, `Content-Length` equal to the GET length |
| `malformedPath` | `GET /bad%2fpath` | 400 |
| `unacceptableAccept` | workload route with `Accept: application/xml` | 406 for B (its media type has an installed codec); 200 for A (plain text is not negotiated) |

The first mismatch throws, stops the schedule and is retained with its gate name, expected value
and actual value. A run that fails a gate writes no timing samples.

## Harness and fixed settings

The load generator uses a single fixed-rate scheduler that emits one request every `1/rate`
seconds. Each request runs on a virtual thread with JDK `HttpClient` in HTTP/1.1 mode and holds one
of `connections` permits; the permit count is the ceiling on concurrent in-flight requests, not a
promise of a fixed number of distinct sockets. The client records a raw sample per measured
request with sequence, offset from the measurement start, whole-request latency in microseconds,
status and error description. Warmup requests are counted separately and never enter the measured
sample set.

Client-side saturation is recorded rather than hidden: late scheduler ticks (`overruns`), requests
skipped because every permit was held (`saturationRejections`), the peak in-flight count and an
`interrupted` flag. Percentiles are nearest-rank p50/p95/p99 computed from the retained samples;
a client with overruns, skipped requests or an interrupted drain is marked saturated. A saturated
client is a reason to discard a comparison, not a reason to report a smaller number.

| Setting | Smoke | Full controlled run | Meaning |
| --- | --- | --- | --- |
| `--order` | `AB` | `AB,BA,BA,AB` | paired schedule (see below) |
| `--rate` | 40 | 200 | offered requests per second |
| `--connections` | 4 | 16 | maximum concurrent in-flight requests |
| `--warmup` | `0ms` | `2s` | requests before the measurement window |
| `--duration` | `400ms` | `30s` | measurement window per trial |
| `--timeout` | `5s` | `10s` | per-request timeout |
| `--port` | 0 | 0 | ephemeral loopback listener per trial |
| `--label` | `smoke` | `controlled` | label retained in every file |

The full settings are overridable with Gradle properties (`benchmarkOrder`, `benchmarkRate`,
`benchmarkConnections`, `benchmarkWarmup`, `benchmarkDuration`) and are recorded verbatim in the
evidence. Build-only checks compile the harness and its tests; neither timing task is reachable
from `check`.

## Environment capture

`environment.json` records OS name/version/architecture, CPU model (from `PROCESSOR_IDENTIFIER` on
Windows or `/proc/cpuinfo` on Linux) and logical processor count, JDK version/vendor/home, VM name
and version, all JVM input arguments with the heap and collector flags called out, the available
garbage collector bean names, the git commit, a clean-tree flag for tracked files, the canonical
command and the raw argument array. Values the platform does not expose are written as null with a
note; they are never guessed.

Resource accounting is captured before and after each measured window:

- `processCpuTimeNanos` and `processCpuLoad` come from `com.sun.management.OperatingSystemMXBean`
  and cover **this whole JVM**, which hosts both the in-process server and the load generator.
  They are not server-only counters.
- `committedVirtualMemoryBytes` is the address space guaranteed to this JVM, not resident memory.
- `rssBytes` is the resident set of this same JVM, read from `/proc/self/status` on Linux and from
  Windows `WorkingSet64` through PowerShell on Windows. The JDK platform MXBean has no
  resident-set counter, so the harness asks the OS: on Windows it runs
  `(Get-Process -Id <pid>).WorkingSet64` for this JVM with a five-second timeout and records the
  command as `rssSource`. If PowerShell is missing, times out, fails or prints no numeric byte
  count, the field stays null and `rssSource` says why. No credential is read, logged or echoed;
  this is process memory only.
- `totalPhysicalMemoryBytes` and `freePhysicalMemoryBytes` are host-wide.
- `gc` holds cumulative collection counts and milliseconds per HotSpot collector bean for this
  JVM, including warmup.

Every trial JSON repeats these scope notes beside the counters. A controlled comparison on
dedicated hardware must keep server and generator CPU resources separate and capture the server
process counters from the server side; the in-process mode used here intentionally does not claim
that separation.

## Where the raw evidence lives

The retained smoke output is under [`reports/server-benchmark/smoke`](../../reports/server-benchmark/README.md):

| File | Contents |
| --- | --- |
| `environment.json` | host, runtime and source facts, plus the first resource snapshot |
| `trial-NN-plain.json` / `trial-NN-json.json` | settings, gate results, client accounting, resource snapshots and reason for every attempt |
| `trial-NN-*-samples.csv` | one row per retained request: sequence, offset, latency, status, error |
| `summary.json` | machine-readable medians and ranges across the raw trials, every attempt and its reason, and the policy notice |

These files are text/JSON/CSV only; no build output is retained. The retained run is labeled
`smoke` and is an **evidence-format check**: it proves that gates, scheduling, accounting and file
writing execute together. Its numbers describe that execution on a shared Windows VM and nothing
else.

## Exact commands

Smoke execution, the one used for the retained evidence:

```sh
./gradlew :benchmarks:server:serverBenchmarkSmoke \
  -PbenchmarkOutputDir=reports/server-benchmark/smoke --max-workers=1
```

Full controlled workload (run on dedicated hardware, with an output path outside the checkout):

```sh
./gradlew :benchmarks:server:serverBenchmark \
  -PbenchmarkOutputDir=/path/to/retained-evidence \
  -PbenchmarkRate=200 -PbenchmarkConnections=16 \
  -PbenchmarkWarmup=2s -PbenchmarkDuration=30s \
  -PbenchmarkOrder=AB,BA,BA,AB --max-workers=1
```

A single external target can be measured with `--url` and `--workload`; paired trials need the
in-process server, so the harness rejects a `--url` schedule with more than one variant.

## Paired-trial procedure and retention

`AB,BA,BA,AB` denotes four balanced pairs: eight measured trials in the order A, B, B, A, B, A, A,
B. Each trial starts a fresh Axiom application and listener on an ephemeral loopback port, runs
all seven gates, then runs the same warmup and measurement settings for its variant. Mutable state
does not carry across trials. Attempts are numbered in schedule order and every one gets a file,
including a failed gate or an interrupted drain; a failure carries its reason and stops the
schedule rather than being dropped so that a later "better" row can be chosen. Rerun the complete
balanced schedule after fixing the cause.

`summary.json` reports medians and inclusive ranges for the raw trial metrics and keeps all
attempts with their statuses and reasons. It is an evidence index, not a conclusion: a pair's
difference in one run is an observation under that run's environment and variability, not an
inference about either variant. Retain the raw samples, environment, trial files and summary
together outside generated build output before cleaning a checkout. Do not commit controlled-run
results; a pull request may quote raw output only when it is labeled non-authoritative and
accompanied by the environment and command. The smoke directory is the committed exception.

## Policy on shared hardware

CI runners, containers and virtual machines share cores, caches and memory bandwidth with other
work. Output from this host establishes only that the harness executes. The repository publishes
no Axiom throughput or capacity figure, no target, no CI gate, no per-variant winner and no
cross-framework ranking. A performance claim requires a controlled run on dedicated hardware with
the fixed settings, environment capture, balanced trials and retained raw evidence described here
and in the [protocol](../server-benchmark-protocol.md).
