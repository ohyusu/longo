# OpenTelemetry observation-layer runtime contract

English | [简体中文](OPENTELEMETRY.zh.md)

> Status: Developer Preview. Qualify real backends, sampling policies and long-term cardinality/SLO independently in deployment.
## 1. Positioning

`longo-opentelemetry` is an independent optional adapter. It subscribes to public, replayable `AgentRunHandle.events()` and derives traces and duration metrics from domain facts:

- API/Core do not depend on OpenTelemetry.
- Production dependencies of the adapter are only Agent API and OpenTelemetry API.
- The application owns SDK, exporter, Collector, sampling, resource attributes and lifecycle.
- OTel data is an observational projection, not a Session, audit receipt or Effect journal.
- The adapter does not participate in the Agent loop or affect execution, authorization, commit or recovery semantics.

This follows OTel's recommendation for library authors: libraries depend only on the API; applications own the SDK. The current mapping does not directly adopt independently evolving experimental `gen_ai.*` names, avoiding reverse freezing of domain events by an external schema.

## 2. Minimal usage

```xml
<dependency>
  <groupId>io.github.ohyusu.longo</groupId>
  <artifactId>longo-opentelemetry</artifactId>
  <version>0.1.0-alpha.1</version>
</dependency>
```

```java
var observer = new OpenTelemetryAgentObserver(openTelemetry);
var handle = runner.start(agent, request);

CompletionStage<Void> telemetry = observer.observe(handle);
AgentResult result = handle.await();
telemetry.toCompletableFuture().join();
```

Call `observe` immediately after `start`. `AgentLoopRunner` replays the retained bounded event history to late subscribers, so a short race does not lose the beginning of a normally recorded stream. Configure `AgentRunnerOptions.maxReplayEvents` for the workload (default 10,000; range 8–1,000,000). Do not treat an observation that fails due to an incomplete or invalid stream as a successful trace. Other Runners must satisfy the same `AgentRunHandle` contract.

The observation completion stage completes only after a valid terminal event and normal publisher completion. Unsupported schema, sequence gaps, mismatched Run ID, duplicate Run start or illegal Tool terminal state make it complete exceptionally. A legitimate undispatched Tool failure creates no duration span. Terminal state of a dispatched Tool must match the original Turn, call ID and name. Terminal classifications use closed enums; invalid values are not copied into the trace. Previously valid spans may already have been exported, so exceptional completion does not imply the ability to retract exported telemetry.

## 3. Export model

### 3.1 Trace

| Span | Start fact | End fact | Meaning |
|---|---|---|---|
| `longo.run` | `run.started` | completed/failed/cancelled | One logical Run |
| `longo.model` | `model.started` | `model.response-observed` / `model.outcome-unknown` or Run termination | One logical model turn can have zero or multiple Provider attempts. Observation alone does not establish response adoption or Session commit |
| `longo.tool` | `tool.started` | `tool.succeeded` / `tool.failed` / `tool.result-rejected` / `tool.outcome-unknown` | Do not fabricate duration for a Tool not dispatched at validation/policy stage; succeeded does not mean Session commit |

All ordinary span events use the fixed name `longo.event`, with event code in an attribute. `model.delta`, `model.tool-call-delta` and arbitrary Provider progress events are not exported, avoiding token-level telemetry growth and content leakage. Spans use explicit domain event timestamps rather than replay time.

### 3.2 Metric

The three current histograms all use seconds:

- `longo.run.duration`
- `longo.model.duration`
- `longo.tool.duration`

The adapter currently creates no independent approval span or approval duration. The **only permitted** metric attribute is `longo.outcome`; actual mapping uses `completed`, `failed`, `cancelled`, `observed`, `succeeded`, `result_rejected`, `outcome_unknown` and `interrupted`, without expanding labels from arbitrary event attributes.

Run/Turn/ToolCall IDs, agent/model/tool names and error/reason codes never become metric labels. Use traces when troubleshooting by name or individual execution rather than creating unbounded time-series cardinality.

## 4. Default privacy boundary

Only the following content may enter spans by default:

- Run/Turn/ToolCall correlation ID;
- agent ID/version, model ID, tool name;
- bounded outcome/disposition/termination classification;
- token reported flag, token count and aggregate Run counts.

The following content is not copied even if maliciously inserted in `AgentEvent.attributes`:

- system/user/model text, prompt, reasoning;
- Tool arguments, Tool result, structured JSON;
- request/session metadata, arbitrary Provider event attributes;
- Provider response ID, approval ID/actor/reason;
- exception class/message, runtime failure reason, attestation payload/digest;
- any attribute not listed in the mapping.

This is a strict allowlist, not a denylist that guesses from field names. Agent/model/tool names are application-configured observable identities. If names themselves contain tenant or personal information, the application must first correct its naming policy.

## 5. Trace context propagation

`observe(handle)` uses the `Context.current()` of the subscribing thread as the parent of the derived `longo.run` span. You can also pass a parent explicitly. The observer reads events after they occur; it cannot change the parent of a model or tool span that has already started.

Capture the parent on the request-handling thread and pass it to the observer, even when subscribing on another thread:

```java
Context requestContext = Context.current();
var handle = runner.start(agent, request);
var telemetry = observer.observe(handle, requestContext);
```

Model adapters and tool calls use separate boundary thread pools. In the model or tool callback assembled for this request, wrap the actual call with `try (var scope = requestContext.makeCurrent()) { ... }`. If the adapter submits asynchronous work, propagate the context to the thread that performs that work and close the scope on that thread. When reusing an Agent, resolve the context for each run instead of capturing one request's parent span in a shared callback.

The [executable example](../../integrations/longo-opentelemetry/src/test/java/io/github/ohyusu/longo/opentelemetry/OpenTelemetryAgentObserverTest.java) uses a real Runner and checks the parent of each model, tool and observer-exported span.

## 6. Version and failure policy

- Current mapping accepts only `AgentEvent` schema v2. v2 separates terminal Tool facts into orthogonal `outcome` and `disposition`. Update mapping and regression corpus before supporting a future schema.
- An unknown event code may be retained as a code attribute under the fixed event name, but all its other attributes are discarded by default.
- Failure/unknown spans use ERROR. Normal business cancellation is not represented as a system exception. Approval events do not create an independent duration span.
- Mapping exceptions terminate the observation stage but must never harm the Agent Run.
- Publisher fatal failure does not record exception messages in telemetry.

## 7. Real Collector gate

OpenTelemetry recommends deploying a Collector near services to offload egress responsibilities such as retry, batching, encryption and sensitive-data filtering. The official troubleshooting guide also recommends the `debug` exporter to verify that a Collector actually received and processed data. The current gate therefore verifies the real wire boundary rather than another in-memory fake exporter:

- official Collector Contrib 0.157.0 binary, pinned version and SHA-256;
- receiver listens on loopback OTLP/HTTP only, avoiding exposure of the test port;
- both traces and metrics pass through real `batch` processor and `debug` exporter;
- Java OTLP exporter is test scope only; production adapter still depends only on OTel API;
- final Collector output must include run/model spans and corresponding duration metrics;
- final Collector output must not include three unique sensitive probes for prompt, instruction and model output.

Run locally:

```bash
export OTELCOL_BIN=/path/to/otelcol-contrib
sh scripts/run-otel-collector-conformance.sh
```

The Collector workflow downloads and verifies the pinned Linux binary and archives Collector logs. The test script owns configuration and process lifecycle. On failure it retains `integrations/longo-opentelemetry/target/otel-collector-conformance.log`.

The gate verifies adapter → Java SDK exporter → OTLP/HTTP → Collector receiver → batch → exporter and end-to-end sensitive-data filtering. Passing does not prove a particular backend, TLS/auth, head/tail sampling, backend attribute limits, alert queries or long-term cardinality/SLO; these belong to deployment acceptance.

References: [Collector deployment](https://opentelemetry.io/docs/collector/), [Collector troubleshooting/debug exporter](https://opentelemetry.io/docs/collector/troubleshooting/), [Java SDK/exporter configuration](https://opentelemetry.io/docs/languages/java/configuration/), [OTLP exporter specification](https://opentelemetry.io/docs/specs/otel/protocol/exporter/).
