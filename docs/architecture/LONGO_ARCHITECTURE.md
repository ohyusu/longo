# Longo architecture

English | [简体中文](LONGO_ARCHITECTURE.zh.md)

> This document defines responsibilities, capability composition and execution boundaries of Kernel, Harness and Product. See [release criteria](../reference/RELEASE_CRITERIA.md) for release qualification and [capability composition and factual boundaries](../reference/CAPABILITY_COMPOSITION.md) for actual combinations.

## 0. Responsibilities

Longo separates the rules for executing an agent from the features used to assemble an application. An embedded agent, a multi-turn assistant and a durable business process can therefore share the same execution rules without sharing the same storage or deployment.

| Layer | Responsibility |
|---|---|
| Product / Host | Select the model, capabilities, configuration and trusted application resources; create and close the runtime. |
| Harness | Manage sessions, input, context and tools. Before each step, resolve and freeze the configuration used for that step. |
| Kernel | Run the model/tool loop, validate inputs and results, preserve their order, enforce limits and distinguish known failures from unknown outcomes. |

Capability modules implement specific integrations, such as model adapters, Skills and MCP. Governance supplies policy and approval. The optional CompileFlow Durable integration recovers execution through the original Process, Effect and Wait. These are separate responsibilities, not additional layers of the agent loop.

An extension package delivers typed capabilities. `HarnessExtension` exposes those capabilities to Harness; it is not a general-purpose plugin lifecycle or service locator. Built-in and external capabilities use the same interfaces. Keep protocol SDKs and implementation dependencies in their adapter modules. Product protocols consume the public runtime or product interfaces.

A running Step uses the bindings selected for it. New configuration applies to subsequent steps. Changes to runtime code require a new runtime generation; durable recovery must resolve the original deployment and binding. See the [capability matrix](../reference/CAPABILITY_COMPOSITION.md) for implemented combinations, and the [reliability benchmark](../reference/ADVERSARIAL_RELIABILITY_BENCHMARK.md) and [HarnessBench](../reference/HARNESSBENCH.md) for separate correctness and task-quality tests.

### Design constraints

- Model and tool declarations are separate from their executable bindings. READ_ONLY and WRITE describe the effect, not determinism, thread safety or retry safety.
- Kernel owns the causal execution rules; Harness owns session continuity and step composition.
- An unknown external outcome is not a failed operation. Local execution and CompileFlow Durable must preserve the same meaning; automatic retries depend on the recovery contract.
- Add a concrete typed extension point only when an actual capability needs it. Do not build a universal activation context, middleware chain or registry.
- The application that creates a resource closes it unless ownership is explicitly transferred. Composing a capability does not transfer ownership.
- Extend existing contracts before adding another runtime, store or execution path. Public compatibility follows the [compatibility policy](../COMPATIBILITY_POLICY.md).

## 1. Execution rules

### 1.1 Why the loop needs execution rules

The basic loop is short:

```text
model terminal response
  -> zero or more tool calls
  -> ordered tool results
  -> next model request or final answer
```

The difficult part is deciding which step can safely happen next. A model may stream half a tool call, a request may time out after reaching an external service, or a user may cancel just as a result arrives. The runtime must answer the following questions before continuing:

- Is the model's terminal response complete and usable? Does the tool call belong to that response?
- Are the arguments valid, and has the host admitted the exact invocation?
- Could the tool already have run? If a write fails, do we know what happened to the external system?
- Is there one settled result per issued call, in the original order?
- Is a proposed final answer valid and accepted by the host?
- When a deadline, cancellation, or budget limit races with a response, which decision takes effect?

These decisions govern the execution loop itself. The kernel owns them so that a model adapter, session store, or product UI cannot independently choose a different answer.

### 1.2 What belongs in the kernel

Before adding a kernel API, ask four questions:

1. Does every correct model/tool loop need this concept?
2. Does it change the next authoritative execution decision?
3. Would implementing it outside the kernel lose an execution boundary, such as the point before dispatch or admission?
4. Will the concept still make sense when model providers, UIs, databases and security systems change?

Only add it to the public kernel API if all four answers are yes. Put cross-module implementation types in the package responsible for their behavior (for example, `core.causal` or `core.interpreter`), not in a package named merely for visibility. The [compatibility policy](../COMPATIBILITY_POLICY.md) determines which interfaces are supported. A concept used by only one host belongs in that host.

See the [Java package layout](PACKAGE_LAYOUT.md) for module boundaries and package decisions.

### 1.3 Execution and recovery guarantees

| Guarantee | Responsible component | Limit |
|---|---|---|
| Correct execution order within one process | Kernel | Does not recover a crashed process or automatically retry external work |
| Session continuity and consistent history | Harness and the configured session store | In-memory sessions do not survive a restart; persisted history does not recover arbitrary interrupted operations |
| Recovery of a running process and its issued operations | CompileFlow Durable | Does not own conversation branches, UI history or product state |

Choose the execution host according to the recovery guarantees your application needs. For example, saving a conversation lets you reopen its history; it does not establish whether an interrupted payment request succeeded.

## 2. Architecture

```mermaid
flowchart TB
  PRODUCT["Product\nNative Agent / Profile / Trust / Runtime Generation"]
  HARNESS["Harness\nSession / typed composition / immutable Step snapshot"]
  KERNEL["Causal Contract + Reference Interpreter\nauthority / occurrence / exact facts / UNKNOWN"]
  CAPS["Capability Plane\nProvider / Skills / MCP / Code / Sandbox"]
  GOV["Governance\nauthority / policy / approval / attestation"]
  DUR["Durable\nProcess occurrence / crash recovery"]
  CF["CompileFlow Process\nAction / Effect / Wait"]

  PRODUCT --> HARNESS
  HARNESS --> KERNEL
  CAPS --> HARNESS
  GOV -. "typed exact admission" .-> HARNESS
  GOV -. "single gates" .-> KERNEL
  DUR -. "alternative host / pure reducer" .-> KERNEL
  DUR --> CF
```

The product or application host assembles the runtime. Harness prepares each step and the kernel runs it. Integration modules supply concrete capabilities. Governance checks permissions; Durable provides an alternative execution mechanism backed by CompileFlow. Neither needs to add a second model/tool loop.

The Maven dependencies enforce these boundaries:

- `longo-api` depends only on the JDK.
- `longo-core` depends on the API, Longo's Protocol module, offline JSON Schema/Jackson and SLF4J API. See the [Core POM](../../longo-core/pom.xml). Protocol reads and encodes values; it does not manage connections, request identity or product lifecycle.
- `longo-harness` uses the API, Core and Protocol for typed extension interfaces, sessions and step preparation. Core does not depend on Harness or Extension.
- Capability modules implement the relevant Harness interfaces. Harness does not depend on MCP, A2A, Docker or browser SDKs.
- `longo-extension` depends on Harness and assembles already-created capability objects and host-resolved artifact information. Harness does not depend on Extension.
- Governance supplies admission gates around exact invocations. The model-facing `ToolSpec` does not carry security permissions.
- The Durable integration depends on CompileFlow's public API; CompileFlow does not depend on Longo.
- The host resolves installation sources, trusted configuration, models and runtime generation. A profile describes the configuration; Harness does not install packages or resolve package versions.
- MCP, ACP, Spring AI, OpenTelemetry and model SDKs remain in integration modules. ACP connects compatible editor clients to the coding runtime; external protocols do not replace Longo's execution rules.

### 2.1 How the loop, Harness and Durable work together

```text
                  Causal Contract evidence
                              ▲
                              │
AgentLoopRunner ─ current reducer/boundaries ─ AgentHarness
                              │
                              └─ Durable certified host/lowering
                                   (CompileFlow drives execution, without wrapping the full Agent loop)
```

- Direct execution and Harness use the same `AgentLoopRunner`. Harness supplies a first-party `CausalCommitter` to read and save conversation records at defined execution points.
- Before a step, Harness resolves a `HarnessStepSnapshot` containing the model, tools and context selected for that step. The kernel executes those bindings; it does not discover extensions.
- Durable uses a CompileFlow Process rather than wrapping the whole `AgentLoopRunner`. It reuses the applicable causal rules but has a separate interpreter and recovery tests.
- Durable execution maps Agent operations to actions in a bundled Process definition. It does not generate a new workflow for each Agent or request. CompileFlow tracks the process position and recovers its original operations.
- The product can display a Durable result in a session. It must not use that display projection as the source of recovery state.

### 2.2 Runtime and deployment identity

The host selects a runtime generation and a deployment. `HarnessRuntimeIdentity` identifies the capability configuration, while the step digest identifies the exact step inputs and bindings. Neither by itself identifies every deployed artifact.

Durable recovery must also check the original deployment artifacts and the execution binding. Configuration and skills are bounded data; the host constructs native capabilities, and independent processes or protocols perform external work. See the [Harness contract](HARNESS_CONTRACT.md).

## 3. Kernel contract

### 3.1 Contract and interpreter

`longo-core` contains the process-local interpreter and the execution rules it implements.

- The contract defines operation identity, ordering, result validation, uncertainty, limits and how concurrent control decisions take effect.
- `AgentLoopRunner` implements the current model/tool loop, tool batches, steering and follow-up inputs, execution phases, executors and validation.

Other interpreters, including Durable, must preserve the same execution rules even when their scheduling and storage differ. See the [Kernel contract](KERNEL_CONTRACT.md).

### 3.2 Required guarantees

Every interpreter must preserve these guarantees:

1. Stream fragments are provisional; only the authoritative terminal model response drives execution.
2. The model response has a closed set of terminal statuses. Unrecognized statuses cannot be treated as success.
3. Message and external-operation identities remain stable.
4. Issued, pending, settled and unknown operations are not lost or left without a corresponding record.
5. The contract advertised to the model matches the binding used for the operation.
6. Validate contracts before dispatching a call or accepting a result.
7. Distinguish operations that may intentionally change external state from read-only operations.
8. Record whether dispatch may have started; preserve unknown outcomes without silently replaying them.
9. Establish the ordering of deadlines, limits, cancellation, control admission, operation settlement and final result admission.
10. Use one exact tool-admission gate and one final-admission gate.
11. A Run has one authoritative terminal result.
12. Observation is bounded and passive; observing an operation cannot change its outcome.

`READ_ONLY / WRITE`, JSON Schema, the synchronous tool batch, `AgentLoopState.Phase` and the current reducer are implementation choices. The synchronous API still requires one settled result per call, in call order, before the next model request. An asynchronous interpreter would need an explicit operation lifecycle and corresponding tests; it cannot change the meaning of existing conversation records.

### 3.3 Responsibilities outside the kernel

Keep the kernel independent of the following features:

- Sessions, conversation trees, branching and forking;
- memory, retrieval and compaction;
- context discovery and lifecycle;
- roles, tenants, ACLs, risk, approval, audit and attestation;
- durable retry, reconciliation, compensation, leases and workers;
- model routing, fallback, credentials and rate limits;
- sandboxes, workspaces, terminals and patches;
- skills, MCP, A2A, multiple agents and subagents;
- OpenTelemetry exporters or specific semantic-convention versions;
- general plugin, dependency-injection, hook or middleware frameworks;
- background scheduling, queues, HTTP and UI behavior.

### 3.4 Extension design

Use explicit interfaces for execution decisions. Avoid general-purpose `Manager/Coordinator/PluginContext` interfaces, observers that alter control flow, multiple middleware layers controlling the same tool call, or implicit control keys in `Map<String,Object>`. Keep provider SDK, Durable and product-specific objects out of the kernel API.

A session checkpoint is not an exactly-once execution guarantee. It records known conversation facts, not every operation an external service might have performed.

## 4. Model responses and failures

### 4.1 Terminal response contract

`ModelResponse` carries a closed, provider-neutral status (see [ModelResponseStatus](../../longo-api/src/main/java/io/github/ohyusu/longo/api/model/ModelResponseStatus.java)):

```java
public enum ModelResponseStatus {
    COMPLETE,
    INCOMPLETE,
    REJECTED,
    UNKNOWN
}
```

Only COMPLETE permits tool dispatch or final admission. INCOMPLETE covers output or context limits, REJECTED covers a known refusal or invalid response, and UNKNOWN means the adapter cannot establish the terminal outcome. The raw provider reason is retained separately as bounded evidence; the kernel does not use it directly for control.

Reference mapping:

| Provider fact | Kernel status |
|---|---|
| normal stop / tool calls complete | `COMPLETE` |
| max tokens / output limit | `INCOMPLETE` |
| safety/content filter/malformed call | `REJECTED` |
| missing/new/ambiguous reason | `UNKNOWN` |

Invariant:

```text
status != COMPLETE
  => no tool dispatch
  => no final admission
  => no heuristic fallback from raw string
```

Adapters must map finish reasons explicitly. An unrecognized reason cannot become a final answer, and truncated tool arguments cannot reach a handler.

### 4.2 Model call failure

`ModelFailureKind` describes what is known about an unsuccessful call. It does not decide whether to retry.

```java
public enum ModelFailureKind {
    KNOWN_FAILURE,
    UNKNOWN
}
```

Report `KNOWN_FAILURE` when the adapter can establish a non-success outcome. This does not automatically mean the call cost nothing or is safe to repeat. Report `UNKNOWN` when the provider's acceptance, billing, response or hosted effect cannot be established.

Once a model call may have started, an unclassified exception, timeout or cancellation cannot prove that it never executed. The runtime preserves that uncertainty as `MODEL_OUTCOME_UNKNOWN` (unless a more specific control decision ends the Run). The kernel does not retry model calls automatically.

Adapters can report a stable error code and a minimum delay suggested by the server. The host's policy and remaining budget determine whether another physical attempt is allowed. See the [model attempt accounting guide](../guides/model-attempt-accounting.md).

## 5. Tools and external effects

### 5.1 Tool, policy and recovery

A `Tool` defines what the application can execute and the arguments and results it accepts. Governance decides whether a particular caller may execute a particular invocation. A Durable host determines how the original operation can be recovered after an interruption. An embedded Local run does not acquire durable recovery merely by using the same tool declaration.

### 5.2 Tool declarations

The [ToolSpec](../../longo-api/src/main/java/io/github/ohyusu/longo/api/tool/ToolSpec.java) exposes only the declaration needed by the model:

```text
name
description
inputContract: JsonSchema | FreeForm
outputSchemaDialect
optional outputJsonSchema
```

Inputs can use JSON Schema or free-form text with an optional grammar. An adapter must reject input forms it cannot express before making a request. Effect kind, risk, approval, capabilities, recovery, compensation, concurrency and timeout belong to the execution or policy layer, not this declaration.

### 5.3 Executable tools

```java
public final class Tool {
    ToolSpec spec();
    EffectKind effectKind();
    Duration timeout();
    boolean completesRun();
    ToolHandler handler();
}

public enum EffectKind {
    READ_ONLY,
    WRITE
}
```

This listing summarizes accessors rather than a complete Java implementation. See [Tool](../../longo-api/src/main/java/io/github/ohyusu/longo/api/Tool.java).

- `WRITE` may change business state. When dispatch may have started and the outcome cannot be established, return `UNKNOWN + STOP`.
- `READ_ONLY` declares no intentional mutation of business state. It says nothing about determinism, cost, idempotency, thread safety or replay.
- The effect kind describes the final composed handler. If an approval or audit decorator fails, classify its actual outcome; do not describe an unknown operation as a known rejection.
- The kernel rechecks accepted cancellation and the deadline at actual tool-handler entry; entering the executor queue does not mean the handler has started. The kernel does not infer retry safety or parallel safety from `READ_ONLY`. The default tool batch is serial. A host may explicitly allow consecutive named read-only calls to execute concurrently, within its configured concurrency limit. Completion tools are excluded from these groups, and results retain the original call order.
- A tool with `completesRun()` can end the Run with an admitted, successful text-only result. Unknown outcomes and STOP still retain their usual meaning.

### 5.4 Tool results

`ToolResult` keeps the external operation's outcome separate from whether the loop should continue. Its `ResultAdmission` separately records local result validation. A rejected result does not prove the external operation failed.

```text
Outcome:     SUCCEEDED | KNOWN_FAILURE | UNKNOWN
Disposition: CONTINUE  | STOP
```

- `UNKNOWN` requires `STOP`.
- An unclassified exception, timeout or cancellation after a WRITE may have been dispatched leaves its outcome unknown unless the adapter can establish a known result.
- A schema error, unknown tool or denied invocation before dispatch is a known failure; the business handler has not run.
- Successful output must pass its output schema before it is accepted into the transcript.
- Local execution does not replay the same invocation automatically.

## 6. Public API

### 6.1 Definition and invocation limits

`Agent` is the reusable definition: identity, version, instructions, model, tools, output contract and provider-neutral options. Its bounded metadata is for application annotations; it grants no authority and is not part of the canonical Agent contract digest. Use typed options and capabilities for provider-specific behavior. The host binds the workspace separately.

The execution budget belongs to each request, not the reusable Agent. For example:

```java
runner.start(agent, request.withLimits(limits));
```

`RunLimits` includes limits on provider turns, tool calls, duration, input messages and characters, output characters, input/output tokens and reported cost. Token and cost checks use the configured usage-evidence policy; reported usage alone cannot guarantee a pre-dispatch cost ceiling. Event buffering and delivery have their own runner limits. The host may impose tighter limits.

`AgentRequest` contains immutable USER messages, bounded request metadata and the invocation's limits. The Session API, rather than this kernel request, carries `SessionId`.

### 6.2 API evolution

The public types `AgentMessage`, `ModelCapabilities`, `ToolSpec` and `RunLimits` are final classes with explicit construction APIs. Their fields can evolve without exposing every field in a record's canonical constructor.

Small closed value types such as `AgentId`, `RunId`, `TurnId`, `MessageId`, `ToolCallId`, `ModelUsage` and cursor/head values can remain records. `ToolResult` separates the operation outcome, result admission, loop disposition and `ToolResultPayload`.

`AgentMessage` uses ordered `MessageContent`; tools use the narrower `ToolResultPayload`. New content forms must preserve ordering, authority, resource identity, size limits and lossless projection in validation, step digests, Session/Durable codecs and the relevant provider adapters. Avoid replacing those specific contracts with a universal content type. Compatibility follows the [compatibility policy](../COMPATIBILITY_POLICY.md).

### 6.3 Stable termination classification

The kernel's `RunTermination` describes why execution ended:

```text
COMPLETED
CANCELLED
LIMIT_REACHED
LIMIT_UNVERIFIABLE
MODEL_FAILURE
MODEL_OUTCOME_UNKNOWN
TOOL_FAILURE
TOOL_OUTCOME_UNKNOWN
REJECTED
HOST_FAILURE
INTERNAL_FAILURE
```

Optional modules add specific detail through their own `reasonCode`, rather than adding every product or capability error to this enum.

### 6.4 Events

Execution, session, approval, attestation and product modules use a shared bounded event envelope with their own event codes. Observer failures are isolated from execution. An observer can report progress or a settled fact; it cannot decide whether a tool runs or change the terminal result. Raw Agent events can contain model text, tool arguments and provider attributes. They are not a redacted telemetry format; use the [OpenTelemetry projection](../reference/OPENTELEMETRY.md) or an explicitly reviewed observer when exporting them.

## 7. Kernel implementation

### 7.1 Internal packages

The internal packages in `longo-core` separate rules from execution mechanisms.

- `core.causal` implements identity and transcript validation, contract checks, result classification, limits and execution decisions.
- `core.interpreter` implements `AgentLoopRunner`, its execution phases, tool groups, steering/follow-up queues, asynchronous boundaries, resource permits and event delivery.

The kernel does not expose a general interpreter plugin SPI or a universal command/effect algebra. The current Java control flow remains directly debuggable, with the normal call stack.

### 7.2 Saving execution history

Saving history only after a tool finishes leaves a gap: the external operation may have happened before its intent was recorded. To avoid that gap, the interpreter accepts one first-party `CausalCommitter` per Run, called at fixed positions. These are the operations it provides:

```text
loadPrior(defaultHistoryLimit, sourceHistoryLimit)
commitInput(admitted caller messages)
commitToolIntent(assistant ToolCall message, exact dispatch plan)
commitToolResult(settled ToolResult message)
commitFinal(admitted final assistant message)
commitContinuation(provisional candidate + runtime-owned feedback)
```

Direct execution uses a no-op committer. Harness supplies a session committer. The prior source window can be larger than the final model request when an explicit context projection is selected; the final request still has to pass its own limits. This is an internal collaboration interface, not an application extension hook.

Tool execution follows this order:

```text
model terminal response
-> validate status and response shape
-> preflight batch: binding, arguments, limits, admission
-> commit ToolCall intent and dispatch plan
   -> rejected/truncated batch: no executable handler;
      commit the corresponding failure/skipped results
   -> accepted batch: dispatch one serial or approved read group;
      classify, validate and commit results in call order
-> close the batch
-> stop, complete, or prepare the next model request
```

The intent records which calls can execute and which adjacent reads may run concurrently. No later serial group can start before the previous group settles. An incomplete response containing truncated tool calls is recorded with rejection results, not executed.

For a model-produced final candidate:

```text
complete model response without calls
-> validate output schema and local state transition
-> FinalizationGate
   -> ACCEPT: commit final; complete unless admitted input continues the Run
   -> CONTINUE: atomically commit provisional candidate + runtime feedback
   -> REJECT: REJECTED without an accepted final commit
```

`FinalizationGate` decides whether the candidate becomes an accepted answer. A queued steering or follow-up input may continue the same Run at an allowed boundary. A successful completion tool follows its own completion path.

Model text deltas are provisional and may be visible before finalization. If a business must hide content until approval, its presentation layer must withhold these deltas. A finalization rejection prevents accepted final output; it does not retroactively remove displayed text. See `AgentLoopRunnerConformanceTest.finalAdmissionBlocksTheCandidateFromTheFinalResult` and the [committer contract](../../longo-core/src/main/java/io/github/ohyusu/longo/core/interpreter/CausalCommitter.java).

### 7.3 Tool and final admission

The host has two decision points:

```text
ToolAdmissionGate
  after exact binding, argument/schema and batch validation
  before executable tool dispatch

FinalizationGate
  after final candidate/schema/state-transition validation
  before accepting the final candidate
```

These are single decision interfaces, not chains of callbacks that can rewrite an invocation or candidate. For example, keeping approval inside the WRITE handler would prevent the kernel from distinguishing an approval timeout before the business call from a timeout after the call might have reached its target. Approval therefore belongs before dispatch.

A deliberate rejection yields `REJECTED`. A gate exception, invalid decision or deadline failure yields `HOST_FAILURE` when the gate is the failed boundary; cancellation retains its own classification. An accepted batch decision is not a lease on the target resource. The application must check current authorization again at the actual effect boundary if the resource requires it.

See [ToolAdmissionGate](../../longo-api/src/main/java/io/github/ohyusu/longo/api/admission/ToolAdmissionGate.java) and [FinalizationGate](../../longo-api/src/main/java/io/github/ohyusu/longo/api/admission/FinalizationGate.java).

## 8. Harness composition and sessions

Harness prepares the inputs needed by the execution loop: session history, the selected model, tools and context. The application supplies the capabilities; Harness combines them using Java interfaces.

```text
Application / Product Host
    -> construct and register capabilities
    -> Harness: session history, model, context, tools
    -> immutable step snapshot
    -> Kernel: execute the selected model and tools
```

A `HarnessExtension` packages already constructed capabilities for registration. It is not a plugin container. The MCP adapter, for example, supplies tools through the same `ToolProvider` interface as an application. ACP clients instead use the public session interface.

### 8.1 Responsibilities

Harness is responsible for:

- registering typed capability interfaces and validating their composition;
- selecting models and options, assembling context, exposing tools and retaining their exact bindings;
- creating an immutable `HarnessStepSnapshot` for every model request, and retaining the selected tool objects until that batch settles;
- identifying the runtime configuration through `HarnessRuntimeIdentity` and each step through its digest;
- managing session identity, versioned history pages, optimistic appends, queued inputs and interrupted-tail repair;
- persisting admitted user messages, tool intent before dispatch, ordered results and admitted final messages when using a session store;
- projecting bounded history and temporary context into a request; reporting concurrent-write conflicts or an uncertain commit.

The kernel still validates the execution transcript and closes each tool batch. Resource and Prompt adapters require their own concrete contracts; they do not automatically become context or tools.

### 8.2 What Harness does not provide

Keep protocol clients, OAuth, process launchers, container engines, browser and LSP implementations outside Harness. Define a shared execution-environment interface only when independent implementations actually need the same contract.

Harness does not scan arbitrary classpaths, download packages, solve versions, hot-reload Java code, or provide dependency injection, a generic registry, event bus or middleware chain. Class loaders, JPMS and JavaScript VMs are not Longo security sandboxes.

It also does not supply business authorization, tenant identity, durable retry or compensation, a distributed lease, multi-writer history merging, product branches or UI state. A saved session is not a suspended Run: reopening it repairs interrupted records, but does not automatically replay model calls or tools. Use Durable when execution must survive a process failure.

### 8.3 Modules and dependencies

```text
Product / resolved configuration
             │
             ▼
 Extension Package/Harness Face ─► typed capability objects
             │                       built-in / skills / MCP
             ▼
       Typed Harness Services
             │
             ▼
            Kernel
```

`longo-harness` contains session and context composition, compaction, input handling, the capability interfaces, their validation, and the runtime and step identity types. It builds the exact inputs consumed by Core.

`longo-extension` depends on Harness and assembles prebuilt capability objects with their descriptors and host-resolved artifact information. Harness does not depend on Extension.

Examples of existing independent modules include:

```text
longo-skills
longo-web-search
longo-mcp
longo-acp
longo-code
```

The ACP adapter exposes the shared Session API rather than supplying a new tool provider. The MCP client implements Harness's tool-provider interface. These dependencies do not pull their protocol SDKs into Harness or Core.

### 8.4 Capability interfaces

When designing a capability, first identify what it may do:

```text
PROVIDE  Supply bounded facts, options or executable bindings
SELECT   Choose one binding from an approved set
PROJECT  Derive a consumer-visible view under explicit rules
DECIDE   Make a decision at a defined execution boundary
OBSERVE  Read committed facts without changing them
```

These five roles explain the composition rules; there is no corresponding generic interface hierarchy. Use concrete contracts such as `ToolProvider`, `ContextContributor`, `ToolExposurePolicy`, `SessionStore` and `ToolAdmissionGate`. Avoid string-keyed service lookup, unchecked casts, or universal middleware.

Built-in and external tool providers follow the same contract. Each interface defines its own runtime, session, step or invocation scope. An extension does not get unrestricted access to mutable global state.

### 8.5 Extension registration and identity

```text
resolve Product/Profile plan
  -> Host resolves exact artifact bytes/source/digest
  -> construct application-owned typed capability objects
  -> validate all longo-extension/provider identities and bounds
  -> deterministic explicit startup assembly
  -> create Runtime Generation identity
  -> each Step materializes dynamic values into a new immutable snapshot
```

`HarnessExtension` contains a descriptor and explicit typed capability objects. It has no generic install callback, dependency lookup, reload/unload or sandbox lifecycle. The host constructs the clients and resources.

`ExtensionPackageManifest` describes a package identity, API compatibility and named entrypoints; it does not authorize execution. The host calculates the source and digest in `ResolvedExtensionArtifact`. Verify the complete set of inputs before changing the builder so a rejected extension does not leave partial registration.

Keep two kinds of identity separate:

- Runtime generation: the host's deployed runtime and its frozen capability configuration. Changing Java implementation or dependencies requires a new generation or process.
- Step snapshot: the context, selected model, options, visible tools, bindings and problems for a particular step. Dynamic discoveries enter subsequent steps, not an already issued request.

A Spring application changes native code by redeploying. ClassLoader, JPMS and PF4J are not security boundaries or public Longo extension APIs.

### 8.6 Capability interfaces and Step snapshots

These interfaces are three examples of Harness's typed capabilities (method signatures abbreviated to omit imports):

```java
interface ContextContributor {
    ContributionIdentity identity();
    CompletionStage<List<ContextItem>> contribute(HarnessStepContext context);
}

interface ToolProvider {
    ContributionIdentity identity();
    CompletionStage<List<Tool>> tools(HarnessStepContext context);
}

interface ToolExposurePolicy {
    ContributionIdentity identity();
    CompletionStage<Set<String>> exposedToolNames(
        List<ToolSpec> tools, HarnessStepContext context);
}
```

The identity is fixed when Harness is constructed. Values returned by a provider can change for each step. `HarnessStepContext` supplies bounded run, session and step information, request metadata, deadline and cancellation; it is not a service locator. Registrations borrow host resources unless ownership is explicitly transferred.

An ordered `ContextProjector` can trim or transform ordinary context but cannot add, remove or replace the canonical leading SYSTEM message or insert SYSTEM elsewhere. Harness validates the transcript after each projection and before the snapshot is fixed. Optional provider failures contribute a bounded `StepProblem` containing stable code, provider identity and exception type summary, not the raw exception message.

The following diagram shows the inputs and checks, not the exact implementation order of every callback:

```text
bounded closed session history + admitted user input
+ ContextContributors / ContextProjectors
+ selected model / options
+ static Agent tools + ToolProviders
    -> validate bounds, names, contracts and bindings
    -> intersect exposure policy results
    -> bind runtime identity
    -> immutable HarnessStepSnapshot + exact Tool objects
    -> exact ModelRequest
```

Every exposure policy sees the same complete immutable tool declarations, and may only retain or hide exact names. Harness intersects the results and preserves the original order and binding. Hidden tools disappear from both the request and executable binding. A policy cannot add, rename, rewrite, reorder, wrap or execute tools. Null, invalid names or failure reject the step.

Duplicate names, invalid contracts, limit violations and required provider failures reject the step before model dispatch. A provider is optional only when the host explicitly registers it as optional. Skills, repository text and remote resources use CONTEXT, not SYSTEM authority. Discovery changes take effect in a later step; a current tool batch executes the objects advertised to that model request.

See [ContextContributor](../../longo-harness/src/main/java/io/github/ohyusu/longo/harness/context/ContextContributor.java), [ToolProvider](../../longo-harness/src/main/java/io/github/ohyusu/longo/harness/tool/ToolProvider.java) and [ToolExposurePolicy](../../longo-harness/src/main/java/io/github/ohyusu/longo/harness/tool/ToolExposurePolicy.java).

### 8.7 Composition rules

Composition rules depend on the specific interface. A provider supplies its own data or bindings; a selector chooses one approved binding, not the last registration. A projector validates its output against the original contract. A narrowing policy can only remove items. A decision boundary must reject invalid decisions, and observers must not affect execution.

For example, several `ContextProjector` instances can run in a defined order, while several tool policies combine internally into one exact `ToolAdmissionGate`. These are different composition rules, not a generic event bus or callback chain.

### 8.8 Trust and execution location

| Kind of capability | Where it runs | Security boundary |
|---|---|---|
| Trusted Java implementation | In the host JVM | Uses the JVM process's permissions; the host explicitly assembles it |
| External capability | Independent process or protocol | The trusted adapter exposes specific interfaces, not the host runtime context |
| ACP or App Server client | Protocol peer | Calls the exposed session or product API |
| Agent-generated or untrusted code | An isolated execution environment selected by the host | Must not be loaded into the shared JVM merely because it implements a Java interface |

Artifact identity, trust, permissions and execution location are separate. A class loader or module system organizes code; it is not a security sandbox. For coding commands, see [execution reliability](../reference/EXECUTION_RELIABILITY.md).

### 8.9 Host configuration

Host configuration selects installed artifacts, protocol sources, configuration references and the model provider. It is declarative data, not executable plugin code or a kernel type. The current host accepts resolved configuration; no general profile package manager or dynamic loader is required.

### 8.10 Resource and protocol integrations

Resource discovery, prompt templates and remote agent delegation need separate domain contracts. Do not implicitly inject discovered resource content into context or treat a remote prompt as SYSTEM instructions. A shared Java interface should be based on equivalent behavior demonstrated by independent adapters. Remote agent delegation is not a current public Harness capability.

The [MCP client](../../integrations/longo-mcp/README.md) implements a bounded Local READ tool profile for the `2026-07-28` stdio protocol. It does not expose Resources/Prompts authority APIs, Tasks, WRITE or durable MRTR recovery. The optional unpublished `longo-mcp-conformance` module directly exercises a pinned official TypeScript SDK v2 peer; broader protocol tests do not imply these features are exposed by the client. MCP Tasks and A2A Task are not CompileFlow Durable operations.

Code's command mechanisms are separate from this interface. `CommandRunner` selects the unconfined host process, local OS sandbox or configured OCI backend. A general Harness execution-environment interface would require independent consumers with demonstrated shared behavior. The [execution reliability contract](../reference/EXECUTION_RELIABILITY.md) specifies the current OCI domain lifecycle and required cleanup evidence.

### 8.11 Session history and model context

The session retains committed conversation facts. Each model request receives a bounded selection of those facts, plus current instructions and temporary context.

```text
fresh SYSTEM from current Agent definition
+ bounded closed conversation tail
+ current USER request
+ ephemeral CONTEXT
```

A small `maxInputMessages` does not by itself prevent opening a larger session. It limits the projected model request. The materializer reads a bounded snapshot suffix, preserving complete tool-call/result groups. Interrupted tails are repaired before use; temporary context is not automatically appended to the canonical conversation. Hosts can separately retain context provenance or snapshots for audit. Untrusted repository instructions enter as CONTEXT.

The default path does not call an LLM to summarize history. Compaction and explicit retrieval/summary preparation are optional Harness capabilities, not kernel requirements.

### 8.12 Interrupted tool batches

When using a session store, the ordinary tool path is:

1. Atomically append the admitted USER input using the observed session version.
2. Call the model and validate its terminal response and tool-call identities, arguments and batch bounds.
3. Commit the assistant tool-call intent **and its dispatch plan** before any tool handler starts.
4. Execute serial groups or explicitly approved concurrent read groups; append their settled results in provider call order.
5. Close the complete batch before the next model request, or commit an admitted final answer at its finalization boundary.

On reopening an interrupted session, `SessionCausalCommitter` validates the existing tail and reads the stored `ToolDispatchPlan`. Already committed results remain unchanged. If the first unresolved call is dispatchable, its execution group may have started, so the unresolved members of that group receive `TOOL_OUTCOME_UNKNOWN`. Subsequent groups receive `TOOL_NOT_STARTED`. If the first unresolved call is not dispatchable, all remaining calls receive `TOOL_NOT_STARTED`. An absent or invalid plan is rejected as `session.invalid-transcript`; recovery does not guess which calls ran.

The repair closes the tail in original order, then stops with `session.unresolved-tool-outcome`. Reopening calls neither the model nor the tools. To continue, submit a new request explicitly after reconciling unknown operations. This is a new Run, not replay of the original one.

If a session append response is lost, treat the commit as uncertain and inspect the original message identity and committed snapshot before deciding what to do. Do not blindly retry an append.

See [SessionCausalCommitter](../../longo-harness/src/main/java/io/github/ohyusu/longo/harness/session/SessionCausalCommitter.java).

### 8.13 Session storage

The [SessionStore](../../longo-harness/src/main/java/io/github/ohyusu/longo/harness/session/SessionStore.java) contract exposes:

- `head(sessionId)` for the current committed head;
- `page(cursor, maxEntries)` for bounded, version-bound pages;
- `append(sessionId, expectedVersion, entries)` for an atomic optimistic append returning a bounded `SessionCommit`.

Entries are contiguous and message identities unique within the session. A duplicate ID is rejected, even if its content is identical. An uncertain commit is different from a known uncommitted rejection.

The file implementation flushes the temporary file, atomically replaces the target and flushes its parent directory where supported. A directory-flush failure can mean the replacement already occurred; do not blindly retry. The default Windows JDK provider does not guarantee directory-entry durability after power loss. Where that guarantee is required, select and verify an appropriate storage backend.

See [file session storage](../../sessions/longo-session-file/README.md) and [PostgreSQL session storage](../reference/POSTGRES_SESSION.md). Kernel API does not depend on either database or filesystem implementation.

### 8.14 Model integrations

Longo uses `AgentModel` for model requests, responses and stream observations. Applications can choose a native adapter, the Spring AI `ChatModel` bridge, or implement the interface directly.

- Native OpenAI Responses preserves continuation items, tool-call identity, indexed stream events and reported usage. Its adapter disables SDK retries on its own service view.
- Native DeepSeek implements the Chat Completions protocol, including provider-private reasoning continuation for tool turns.
- Spring AI is an optional mapping and transport bridge. Longo does not use Spring's ChatClient, advisors, memory or tool loop. For strict physical-attempt accounting, verify that SDK retries, transport replay, redirects and nested model calls are disabled. Borrowed OpenAI clients and ChatModel instances reject strict dispatch by default; explicitly declare `singlePhysicalAttemptGuaranteed()` only after that verification.
- A custom model adapter must obey the same execution, terminal-status, identity and usage contracts.

First-party OpenAI, Zhipu and Anthropic packs use controlled transports. Protocol replay verifies request counts, not nonexecution of a failed or cancelled remote request.

The runtime owns tool execution, sessions, context and result classification. Provider adapters do not replace it. Tool discovery or search contributes through the selected Harness capability before the next step, not through a second tool registry.

See [provider conformance](../reference/PROVIDER_CONFORMANCE.md).

## 9. Governance

### 9.1 Responsibilities

Governance checks an exact tool invocation against policy, actor, tenant, grant scope and approval expiry. Deployment admission can check the Agent contract against an admission manifest. Step attestation records the canonical Agent contract and `HarnessStepSnapshot.digest()`. The module retains relevant audit and failure records. The Host configures the API `FinalizationGate` through `AgentRunnerOptions`. For example, missing evidence may trigger `FinalizationDecision.reject("missing.evidence", "Evidence required")`. Without a gate the kernel accepts candidates that passed the preceding checks.

The model-facing `ToolSpec` contains the tool declaration, not the application's risk or approval policy.

### 9.2 Composition

Compose tool policy and approval into one `ToolAdmissionGate`, after validation and before dispatch. Compose final-output checks into one `FinalizationGate`. If the product needs input admission, perform it before starting the kernel. Audit observes events or saves step attestations without changing the execution decision.

In Durable execution, approval can enter a CompileFlow Wait and later resolve through its original trigger. Do not wait for a human inside an external-effect callback or store a process-local future as durable state.

## 10. Durable execution

### 10.1 Process execution and recovery

CompileFlow defines execution and recovery for a Process Action. An Action is either `ActionExecution.REPLAYABLE` or `EFFECT`. Its `EffectPolicy` describes manual, retry or reconcile recovery, including attempts, delays, recovery deadlines and a reconciliation Action. A Process can resolve an `EffectRecoveryPlan` before issuing an operation; the selected plan is fixed for that operation.

Longo uses two bundled TBBPM definitions. Ordinary Durable Runs, including Managed Sessions without Context or Child controllers, use `durable-agent`. Managed Sessions with either controller enabled use `durable-agent-managed-v1`, with only the enabled controllers participating. Ordinary starts use `ProcessDefinition.Classpath`; prepared starts retain the exact source as an Inline definition. CompileFlow drives the original Run using that definition. The Agent contract does not depend on BPMN or TBBPM syntax.

### 10.2 Mapping agent work to process actions

The Durable module uses the bundled process definitions rather than compiling a new workflow for each Agent, tool set or request. `DurableAgentDeployment` supplies the Agent, borrowed Harness, approved model/tool bindings and deployment identity; `AgentRequest` supplies the invocation. The stored continuation and retained frame refer to the exact binding.

```text
deterministic prepare/admit/reduce/finalize steps
    -> Action execution="replayable"

Harness Step materialization
model request
External tool call (including external reads)
external FinalizationGate decision
    -> Action execution="effect"
       + occurrence-frozen EffectRecoveryPlan
```

- Replayable actions are limited to deterministic computation with no external dependency. `READ_ONLY` does not imply replayability: an external read may be billed, time-dependent or nondeterministic.
- Model and tool calls are effects, with manual recovery by default. Automatic recovery requires the exact `DurableModelBinding` or `DurableToolBinding` and its explicitly configured recovery contract.
- Structural tool-batch validation is replayable. When there is no host gate or no executable call, no external admission effect is needed.
- Recovery plans are resolved from the selected binding before issuing an operation. They do not become fields of the reusable Agent or Tool declaration. Tools share the same execution topology.
- CompileFlow retains the original resolved process definition. A semantic source change creates a different definition digest; managed publication can use versioned Process references. The deployer must keep the original implementation.
- Retry and reconcile use the original effect identity supplied by CompileFlow (the `effectId` metadata). Normal tool results and reconcile-confirmed results pass the same output validation; unresolved outcomes go to CompileFlow recovery.
- The synchronous application adapter uses cooperative deadlines. It cannot guarantee arbitrary Java thread termination.

See the [Durable integration guide](../../integrations/compileflow/longo-durable/README.md) for assembly and runnable examples.

### 10.3 Deployment and step identity

Durable retains the deployment binding and the current step separately.

- `DurableAgentBindingIdentity` includes the Harness capability digest, Agent contract, approved model/tool identities and their contracts, implementation and recovery-policy digests, plus the host-computed deployment artifact digest. The runtime generation number is diagnostic.
- `DurableAgentFrame` contains the binding digest, committed `DurableStepEvidence`, portable reducer state, request/deadline and current operation state. Immutable content storage retains larger material.
- CompileFlow holds a compact `DurableAgentContinuation` referencing the frame. External observations, their times and the next continuation are retained through durable receipts.

Each model step prepares, materializes, admits and dispatches. The context, visible tools, selected model and options can vary within the approved deployment. After the step evidence commits, recovery reads that evidence rather than rediscovering mutable sources. An action checks the original binding before dispatch. If the historical implementation or binding is unavailable, stop; a same-named current model or tool is not an acceptable replacement. A new runtime generation can recover work only if the required semantic deployment identity still matches.

See [DurableAgentBindingIdentity](../../integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable/binding/DurableAgentBindingIdentity.java).

### 10.4 Session, approval and finalization

CompileFlow drives Durable execution and owns its persisted process position and operation facts. Longo's session and product views display those facts, but they do not independently recover or dispatch the same operation. Send controls through the supported product or integration APIs rather than modifying process state directly.

The Durable tool-admission decision can require approval. `REQUIRE_APPROVAL` binds the original call and enters a CompileFlow Wait; the original one-shot WaitToken resolves it. It does not hold an external policy call open until a person responds. Step materialization itself is an effect, so recovery does not repeat external contributors for an already committed step.

Finalization validates the candidate locally, invokes the historical host's finalization gate as an Effect, retains the decision and applies it without external I/O. Recovery reconciles the saved receipt; it does not call the gate again when the outcome is unknown. `CONTINUE` retains the candidate and runtime feedback before materializing the next step; a missing or failed gate result is not an invented approval.

The Durable module is a preview outside the default SDK release reactor. Validate the actual paired PostgreSQL crash/race cases, historical definition and deployment retention, approval and reconnect behavior, and the target business transaction. See [Durable conformance](../reference/DURABLE_CONFORMANCE.md).

## 11. Capabilities and products

| Capability | Implementation | Connection to the runtime |
|---|---|---|
| Model providers | Adapter modules | Implement `AgentModel` and map terminal statuses |
| Skills | `longo-skills` | Supply bounded context and tools |
| Web search | `longo-web-search` | Supplies tools; the host controls network access and credentials |
| MCP | `longo-mcp` | Supplies Local READ tools through `ToolProvider` |
| ACP | `longo-acp` | Maps supported protocol operations to the shared Session API |
| Sandbox and commands | Code-owned backends | Select and verify a concrete command execution mechanism |
| Code | `longo-code` | Workspace tools and context |
| Governance | `longo-governance` | Tool policies, step attestations and audit |
| Durable | CompileFlow integration | Alternative persistent execution and recovery |
| Telemetry | OpenTelemetry adapter | Observes bounded events |
| Identity and credentials | Application host | Supplies authenticated access and authorized resources |

A product may be an embedded Java application, CLI, IDE, application server or enterprise platform. It constructs resources, selects configuration and models, defines UX and permissions, and owns runtime lifecycle. There is no universal Product framework that applications must implement.

## 12. Common design cases

| Situation | Handling |
|---|---|
| Session history larger than the model context | Read a bounded, complete history suffix; enforce the final request budget |
| Image, file, audio or resource input | Check the end-to-end adapter contract; reject unsupported or lossy mappings |
| New finish reason | Map to `UNKNOWN`; do not dispatch tools or accept a final answer |
| Private reasoning/continuation | Retain the opaque data required by the adapter; do not use it as authorization |
| Path/network permissions | Check the exact invocation at the host and execution boundary |
| Durable approval | Wait/Trigger, without blocking a kernel thread for a person |
| Business idempotency and reconciliation | Explicit recovery and application contract |
| Concurrent session writers | Optimistic version checks; report conflicts |
| Background work surviving a crash | Use Durable execution, not a saved conversation alone |
| Free-form tool input | Validate the supported input contract; do not confuse it with message content |
| Discovery changes during a step | Keep the current binding; apply the new result to a later step |
| Invalid extension configuration | Validate before changing the builder |
| Changed Java implementation | Create a new runtime generation |
| Untrusted or generated code | Use an explicitly selected and verified isolation mechanism |
| Recover work after deployment change | Verify the original process, artifact and execution binding |

## 13. Failure behavior to verify

The following scenarios describe the behavior a candidate must demonstrate, not results from a particular historical run.

| Fault | Required behavior |
|---|---|
| Unrecognized model finish reason | No tool dispatch or final admission |
| Output-limited response contains truncated tool calls | No handler runs; record the corresponding failures |
| Untyped model exception after possible dispatch | `MODEL_OUTCOME_UNKNOWN` |
| Adapter establishes known model failure | `MODEL_FAILURE` |
| WRITE times out or is canceled after possible dispatch | Preserve `UNKNOWN` and stop |
| Invalid input/output schema | Reject before handler execution or result admission, respectively |
| Crash during a multi-call batch | Keep committed results; use the stored plan to mark the possibly started group as unknown and subsequent calls as not started |
| Crash after committing tool intent but before a result | Use the stored dispatch plan; never automatically replay the group |
| Business write commits but its result is lost | Preserve uncertainty; reconcile the original operation |
| Session append response lost | Resolve commit knowledge from the original identity and snapshot |
| History projection cuts through a tool batch | Keep the call/result structure closed |
| Long history with a small request budget | Bounded history reads and a valid projected request |
| Approval arguments change | Check the exact new invocation |
| Durable external read interrupted | Do not replay solely because it is read-only |
| Durable write has an unknown outcome | Apply the frozen recovery policy |
| Session and Durable views coexist | Only one execution host dispatches the original operation |

See [release criteria](../reference/RELEASE_CRITERIA.md) for verification requirements and the [Durable conformance guide](../reference/DURABLE_CONFORMANCE.md) for persistent execution tests.
