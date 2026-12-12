# Local Runtime performance and resource baseline

English | [简体中文](PERFORMANCE_BASELINE.zh.md)

> This document describes the Local Runtime synthetic regression gate and report schema v1.
> Passing results apply only to the source, toolchain and environment actually exercised. They do not establish live Provider, database or business end-to-end SLOs.

## Test scope

The `soak` Maven profile runs in-process text and tool-call tests using the production `AgentLoopRunner`. Tests verify each result, sampled event streams and thread release, and measure throughput, P99 latency and post-GC heap growth. Measure live Provider, disk and database latency in the respective deployment environments.

## Workload and measurement

- **text**: one immediately completed Provider turn;
- **tool**: a Provider proposes one `READ_ONLY` Tool, Runtime completes schema/policy/tool/transcript boundaries, and a second Provider turn completes;
- default concurrency 32; extended verification concurrency 64;
- warm up each workload and run in batches; validate termination and final text for every Run;
- every 1,000 Runs, validate identity, schema, sequence and terminal state of the complete replay stream;
- latency is measured from before `runner.start` until the result future completes, including admission, loop, event generation and result assembly;
- after closing the runner, wait at most 5 seconds for owned workers to reach zero; record heap delta after explicit GC;
- report: `testing/longo-soak-tests/target/longo-soak-report.json`.

## Default thresholds

| Metric | Text | Tool |
|---|---:|---:|
| Minimum throughput | 1,000 runs/s | 500 runs/s |
| Maximum P99 | 100 ms | 250 ms |
| Failures | 0 | 0 |

Common resource gates:

- default wall-clock ceiling: 120 seconds; extended verification: 600 seconds;
- post-GC retained heap delta at most 256 MiB;
- zero owned `longo-*` workers after `AgentRunner.close()`;
- all sampled event streams are complete and contiguous.

## Run and report

Run a larger workload from the repository root:

```bash
./mvnw -B -ntp -Psoak -pl :longo-soak-tests -am verify \
  -Dlongo.soak.textRuns=100000 \
  -Dlongo.soak.toolRuns=20000 \
  -Dlongo.soak.concurrency=64 \
  -Dlongo.soak.maxSeconds=600
```

When comparing runs, keep workload, sampling interval and toolchain constant; retain the commit ID, JVM parameters and machine specifications alongside the JSON.

## Configuration

| Maven property | Default | Meaning |
|---|---:|---|
| `longo.soak.textRuns` | 5,000 | Number of text Runs |
| `longo.soak.toolRuns` | 1,000 | Number of tool Runs |
| `longo.soak.concurrency` | 32 | In-flight Runs in a batch, range 1..1,024 |
| `longo.soak.eventSampleEvery` | 1,000 | Complete replay validation interval |
| `longo.soak.maxSeconds` | 120 | Overall wall-clock ceiling |
| `longo.soak.maxRetainedBytes` | 268,435,456 | Maximum post-GC heap delta |
| `longo.soak.minTextThroughput` | 1,000 | Minimum text runs/s |
| `longo.soak.minToolThroughput` | 500 | Minimum tool runs/s |
| `longo.soak.maxTextP99Millis` | 100 | Maximum text P99 |
| `longo.soak.maxToolP99Millis` | 250 | Maximum tool P99 |

`.github/workflows/soak.yml` runs the 100,000/20,000 workload on demand and retains raw JSON reports for 7 days.

## Stable release performance acceptance

A 1.0 performance claim also requires independent evidence outside the local synthetic gate:

1. Consecutive candidate trends for JDK 17/21/25 and target Linux configurations.
2. 24-hour steady state and one 7-day soak, including cancellation, deadline, overload and fault injection.
3. Combined evidence for capacity, disk growth, recovery and cardinality of PostgreSQL Session, Durable Worker/Outbox, file audit and OTel Collector.
4. Distributions of rate limiting, stream interruption, long responses and missing usage for live OpenAI/Anthropic providers.
5. End-to-end SLIs/SLOs defined by design partners' business traffic, rather than applying synthetic Runtime numbers directly.
