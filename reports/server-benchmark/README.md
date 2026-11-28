# Retained server benchmark evidence

`smoke/` is the retained output of the short, deterministic task

```sh
./gradlew :benchmarks:server:serverBenchmarkSmoke \
  -PbenchmarkOutputDir=reports/server-benchmark/smoke --max-workers=1
```

It is an **evidence-format check, not a measurement**. It shows that the correctness gates,
fixed-rate scheduler, virtual-thread load generator, resource accounting, paired-trial
bookkeeping and JSON/CSV writers all execute and produce files on this shared Windows VM. No
number in these files is a performance claim, capacity figure, target or framework ranking. See
[the report](../../docs/reports/server-benchmark-report.md) for the workload contract, counter
scopes and retention rules.

The files are text, JSON and CSV only. `environment.json` records the host and runtime facts,
`trial-*.json` records each attempt with its gates and accounting, `trial-*-samples.csv` retains
one row per request, and `summary.json` holds the medians/ranges and every attempt including
failures. The captured `commitSha` is the base commit (`9284074`) because the harness and this
evidence were uncommitted when the smoke run was made; `cleanTree` is therefore false. A controlled
run on dedicated hardware must start from a clean tree and retain its evidence outside the
checkout.

Do not commit results from controlled runs. This directory is the committed exception: it exists
to keep the evidence format reviewable.
