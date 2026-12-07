# Longo architecture

English | [简体中文](LONGO_ARCHITECTURE.zh.md)

> This document defines responsibilities, capability composition and execution boundaries of Kernel, Harness and Product. See [release criteria](../reference/RELEASE_CRITERIA.md) for release qualification and [capability composition and factual boundaries](../reference/CAPABILITY_COMPOSITION.md) for actual combinations.

## 0. Positioning and responsibilities

The Native Agent in Longo 0.1 has three layers with distinct responsibilities:

1. **Product**: selects the complete Native Agent, Profile, trust, application resources and Runtime Generation.
2. **Harness**: owns Session, Turn, Step, Context, Compaction, Inbox, typed composition and immutable Step snapshots.
3. **Causal Kernel**: process-local, provider-neutral causal safety interpreter.

The Capability Ecosystem is an implementation plane connected to Harness. Governance and CompileFlow Durable are orthogonal semantic owners of authority/policy and automatic crash recovery, respectively. Typed Extension Fabric is a composition law of concrete contracts. Extension Package is a delivery artifact; `HarnessExtension` is one of its typed faces; Profile is a manifest; composition is an operation. They are real concepts, not additional Runtime layers.

> **Product chooses. Harness composes. Kernel guarantees. Capabilities implement. Governance authorizes. Durable recovers.**

In one sentence:

> **Small kernel. Open seams. Typed extensions. Deterministic composition.** Kernel decides only whether a terminal model response can become the next authoritative fact and whether a Tool may already have produced a business side effect. Harness freezes the current Step through concrete typed seams. Product Host owns native assembly and application Runtime Generation. Capability Modules implement specific protocols/backends. Governance decides authority. CompileFlow Durable decides only how an explicit Process occurrence recovers.

The technical positioning is narrower: **a correctness-first runtime for reliable autonomous agents on the JVM**. The first-party product is **an evidence-driven software engineering agent with deep JVM intelligence**. Kernel/Harness layering, Java-native execution, Session recovery, Sandbox, Permission, Async Tool, Skills, MCP/A2A/ACP, Tool Search, checkpoint, compensation, Planner and Multi-Agent are ecosystem baselines, not isolated correctness evidence. Cross-Runtime comparisons should use the same fault injection, oracle and evidence contract. See [Adversarial Reliability Benchmark v1](../reference/ADVERSARIAL_RELIABILITY_BENCHMARK.md) for deterministic fault scenarios. HarnessBench independently verifies JVM engineering tasks in real repositories and Coding quality.

The central principle is: **Everything above correctness invariants is extensible, but not everything is a Plugin.** Tool is still Tool, Session is still Session, and FileSystem is still FileSystem. Extension Package can be open, but `HarnessExtension` is only the Harness face of explicit typed capability objects, not an owner of universal activation context. Skills, MCP, A2A and Sandbox belong to Harness capability domains; ACP is the interoperability edge between Product and Coding Agent. Their implementations must remain in independent artifacts, not put SDKs, Docker, browsers or remote protocols in `longo-harness`. Built-in and third-party capabilities must use the same typed seam. Product protocols call only the public Product/Runtime surface. Product/Harness can orchestrate Governance and Durable without taking away their semantic ownership.

An executing Step retains exact executable bindings; new configuration and dynamic capabilities affect subsequent materialization only. Native code changes require constructing a new Runtime. Durable recovery must locate the original deployment and semantic binding.

### Design constraints

- Kernel maintains causal execution, strict terminal states, Tool results and uncertainty; Harness owns Session continuity and context.
- Separate Tool declaration from executable binding. READ_ONLY / WRITE express external-effect boundaries only, not determinism, thread safety or replayability.
- Unsettled tools are not automatically replayed. Local interpreter and CF Durable driver share verified causal semantics but separately own execution and recovery.
- Only typed seams required by real capabilities enter Harness; no generic activation graph, service locator or middleware.
- Extension is a delivery unit, not a domain parent interface. Capabilities are borrowed by default; the actual resource owner manages their lifecycle.
- Built-in and external capabilities use the same domain contract. Step composition can change dynamically; runtime code is assembled as independent generations.
- Public qualification of extension contracts requires actual heterogeneous consumers, fault semantics and release verification.

## 1. First principles and ownership test

### 1.1 The unavoidable question

An Agent loop can be reduced to:

```text
model terminal response
  -> zero or more tool calls
  -> ordered tool results
  -> next model request or final answer
```

But whenever a Tool may modify the external world, the Runtime must answer:

- Is the terminal response complete, trusted and usable for control?
- Is the ToolCall an authoritative part of that terminal response?
- Are arguments validated before dispatch?
- Could the Tool already have been dispatched?
- After a dispatched WRITE fails, is the external outcome known failure or unknown?
- Does each ToolCall have exactly one ordered ToolResult?
- Does the final candidate pass local contract and final admission?
- Which wins at the linearization boundary: cancel/deadline/budget or terminal response?

These facts cannot be lifted into Provider, Session, Policy, Product or Durable while retaining identical meaning, so they belong to Kernel.

### 1.2 Ownership decision

For any candidate concept, ask in order:

1. **Universal**: Does every correct model/tool loop need it?
2. **Causal**: Does it change the Kernel's next authoritative fact?
3. **Unliftable**: Can a wrapper preserve the exact position before dispatch/admission?
4. **Stable**: Will its meaning survive five years of changes in Provider, UI, database and security products?

Only concepts meeting all four conditions enter the public Kernel API. Cross-artifact collaboration types belong to actual semantic owners (for example `core.causal` / `core.interpreter`), with support levels determined by the explicit compatibility ledger. Generic packages named by visibility are prohibited in project source. Facts needed by only one kind of Host belong in its owning module.

See [Java package layout](PACKAGE_LAYOUT.md) for semantic package partition, split criteria and dependency evidence for Code/Product Host flat-package exceptions.

### 1.3 Three classes of reliability commitments

| Commitment | Owner | Explicit noncommitments |
|---|---|---|
| process-local causal safety | Kernel | Crash recovery, session storage, automatic retry |
| runtime composition + crash-safe conversation facts | Harness | General workflow resume, exactly-once, automatic Tool replay |
| crash-safe Process occurrence | CompileFlow Durable | Session tree, UI history, Agent product state |

"More reliable" does not mean stacking three state machines. Choose one canonical execution host and treat other systems as explicit inputs or projections.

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

Arrows mean "calls/depends on its stable contract"; Product is the composition root. Capability is an implementation plane, not a fourth layer. Product/Harness may orchestrate Governance/Durable without taking their semantic ownership. Fabric is a design law, not a universal Runtime dependency. Extension delivery artifact depends on Harness typed seams; Harness does not depend on Extension delivery. A detailed module diagram may also show delivery, adapters and Profile, but noun count must not be mistaken for Runtime layer count.

Dependency rules:

- `api` depends only on JDK.
- Production dependencies of `core` are `api`, first-party `protocol`, offline JSON Schema/Jackson and SLF4J API; see [Core POM](../../longo-core/pom.xml) for exact dependencies. Protocol provides strict JSON reading and pure value encoding/decoding, not connection, request ledger or product lifecycle ownership.
- `harness` depends on `api + core` and contains concrete typed contracts, Session and Step materialization; `core` does not depend on Harness/Extension.
- Capability modules depend on **concrete typed seams** frozen by Harness evidence. Harness does not depend in reverse on MCP/A2A/Docker/Browser SDKs.
- `extension` depends on Harness and deterministically assembles only already constructed typed capability objects and Host-resolved artifact evidence into the builder. Harness does not depend on it.
- Governance assembles Tool/Runner/Gate, without writing security authority into `ToolSpec`.
- Durable depends on CompileFlow public API; CompileFlow does not depend on Agent in reverse.
- Product is the composition root, resolving installation sources, trust, configuration, provider selection and Runtime Generation. Profile is only its declarative manifest input. Harness implements no marketplace/version solver.
- MCP, ACP, Spring AI, OTel and Provider SDKs are independent protocol or integration boundaries. ACP connects editors/clients to the Coding Agent product. External protocols do not replace the Native main path.

### 2.1 Actual relationship between Agent loop, Harness and Durable

```text
                  Causal Contract evidence
                              ▲
                              │
AgentLoopRunner ─ current reducer/boundaries ─ AgentHarness
                              │
                              └─ Durable certified host/lowering
                                   （CompileFlow 驱动，不调用完整 Agent loop）
```

- Direct and Harness execution currently share the same `AgentLoopRunner`; Harness inserts necessary storage boundaries through a **single first-party causal committer**.
- Harness resolves and freezes immutable `HarnessStepSnapshot` before each model/dispatch causal boundary. Kernel only consumes resolved Agent, Tool and Context; it does not discover capabilities.
- Durable does not run `AgentLoopRunner` and wrap each step as an Effect, nor infer recovery position from Session. It can reuse current pure state semantics, but CompileFlow-driven topology is a different interpreter mechanism requiring independent certification.
- Durable lowers an immutable Agent Plan to a Process definition; CompileFlow is the sole program counter.
- Product may project completed Durable results into Session, but that projection does not participate in Durable recovery.

### 2.2 Runtime and deployment identity

Host owns Runtime Generation and deployment identity. HarnessRuntimeIdentity and Step digest describe capability composition and current execution facts, respectively, not artifact identity of the entire product. Durable Run recovery must also check original deployment artifacts and semantic binding.

Configuration and Skill are bounded data. Host explicitly assembles Native capabilities. Independent processes or protocols own external execution. See [Harness contract](HARNESS_CONTRACT.md) for specific constraints.

## 3. Kernel Contract

### 3.1 Contract and Reference Interpreter

The physical module `longo-core` remains unchanged, but semantically it separates:

- **Causal Contract**: the authority, occurrence identity, no-orphan rule, exact binding, UNKNOWN, bounds and linearization that every supported interpreter must always preserve;
- **Reference Interpreter**: the sequential loop, complete Tool batch, steer/follow-up consumption timing, state phase, executor and validation algorithms currently used by `AgentLoopRunner`.

0.1 provides one production interpreter. Within a process-local Run, it converts terminal model responses into a complete ordered set of Tool observations or a final answer that passes final admission. Other interpreters must also satisfy the following causal constraints; see [Kernel contract](KERNEL_CONTRACT.md).

### 3.2 Requirements for every supported interpreter

1. Separate provisional observation from authoritative terminal Model fact.
2. Closed, fail-closed model terminal status.
3. Stable message/external-operation occurrence identity.
4. No lost or orphaned issued/pending/settled/unknown facts.
5. Consistency of advertised contract and executed binding throughout the authoritative lifetime.
6. Contract validation before authoritative dispatch/admission.
7. Distinction between operations that may change externally meaningful state and those without intentional mutation.
8. Linearized possible-dispatch facts, conservative UNKNOWN and no hidden replay.
9. Linearization of hard bounds, deadline, cancellation, control acceptance, settlement and final authority.
10. One exact pre-dispatch Tool admission gate and one final admission gate.
11. A Run produces exactly one authoritative final result.
12. Bounded passive observation that cannot change execution truth.

Current `READ_ONLY / WRITE`, JSON Schema, ordered complete Tool batch, `AgentLoopState.Phase` and deterministic reducer are 0.1 reference mechanisms, not constitutional requirements to use these Java shapes/algorithms forever. The current synchronous Tool API still strictly preserves one-to-one correlation and closure in original order. A future async interpreter must add and prove an explicit occurrence lifecycle, not silently reinterpret existing transcripts.

### 3.3 What Kernel never owns

- Session, conversation tree, branch, fork;
- long-term memory, retrieval, compaction;
- Context source discovery and lifecycle;
- Role/tenant/ACL/risk/approval/audit/attestation;
- Durable retry, reconcile, compensation, lease, worker;
- Provider routing/fallback, credential, rate limit;
- sandbox, workspace, terminal, patch;
- Skills, MCP, A2A, multi-agent, subagent;
- OTel exporter or any specific semantic convention version;
- generic plugin/DI/hook/middleware OS;
- background scheduling, queues, HTTP/UI product semantics.

### 3.4 Prohibited extension shapes

- Universal interfaces such as `Manager/Coordinator/PluginContext`.
- Observers that can change control flow.
- Multiple before/after middleware chains jointly owning Tool dispatch.
- Magic keys with implicit control semantics in `Map<String,Object>`.
- Freezing Provider SDK, Durable or product objects in advance of future possibilities.
- Claiming general exactly-once from Session checkpoints.

## 4. Model boundary: terminal status and failure classification

### 4.1 Target protocol

`ModelResponse` must contain a Provider-neutral closed status:

```java
public enum ModelResponseStatus {
    COMPLETE,    // 只有它允许 Tool dispatch 或 final admission
    INCOMPLETE,  // output/token/context limit 等，任何 ToolCall 都不得执行
    REJECTED,    // safety/refusal/malformed protocol 等已知非成功终态
    UNKNOWN      // adapter 不认识或无法证明的终态，fail closed
}
```

Raw provider reason is retained only as bounded evidence, never directly driving Kernel.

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

This fixes the fail-open behavior of an implementation recognizing only `length/max_tokens/max_output_tokens`: no new reason may be mistaken for a complete final answer, nor may a Tool execute with truncated arguments.

### 4.2 Model call failure

`ModelFailureKind.RETRYABLE` must be removed. Retry is Host policy, not external call outcome.

```java
public enum ModelFailureKind {
    KNOWN_FAILURE,
    UNKNOWN
}
```

- Report `KNOWN_FAILURE` when an adapter can prove that the request did not produce a successful response.
- Report `UNKNOWN` when Provider acceptance, billing, response or hosted effect cannot be established.
- Once the model boundary is `possiblyStarted`, conservatively downgrade any unclassified exception to `MODEL_OUTCOME_UNKNOWN`.
- Timeout/cancel after dispatch may have started is likewise `MODEL_OUTCOME_UNKNOWN`.
- Kernel does not automatically retry Model.

Provider retry recommendations, `retry-after` and error category may enter adapter evidence but cannot directly control the loop.

## 5. Tool / Effect

### 5.1 Boundary between Tool, governance and recovery

Tool describes callable operations and their inputs/outputs. Governance owns call permission; Durable Host owns persistent recovery. Local execution does not undertake recovery policies that are not enabled.

### 5.2 `ToolSpec` describes only model-facing declaration

Target fields:

```text
name
description
input JSON schema + dialect
optional output JSON schema
```

These fields do not belong to `ToolSpec`: effect, risk, approval, capability, recovery, compensation, concurrency, timeout.

### 5.3 Executable `Tool`

```java
public final class Tool {
    ToolSpec spec();
    EffectKind effectKind();
    Duration timeout();
    ToolHandler handler();
}

public enum EffectKind {
    READ_ONLY,
    WRITE
}
```

Semantic boundaries:

- `WRITE`: invocation may change application-observable business state; if the outcome cannot be proven after dispatch, it must be `UNKNOWN + STOP`.
- `READ_ONLY`: declares no modification of application business state; it **does not** declare purity, determinism, idempotency, no cost, thread safety or automatic replayability.
- Effect describes business semantics of the final composed handler. Governance decorator approval/audit failure must be explicitly classified; unknown cannot be written as known rejection.
- Kernel does not automatically retry based on `READ_ONLY` or infer parallel safety from it.
- The 0.1 reference interpreter executes Tool calls in one batch sequentially by default.

### 5.4 Tool result

Execution outcome and loop advancement remain orthogonal. Current `ToolResult` also independently retains local result admission `ResultAdmission`: result-validation rejection cannot be rewritten as external operation failure.

```text
Outcome:     SUCCEEDED | KNOWN_FAILURE | UNKNOWN
Disposition: CONTINUE  | STOP
```

Strong invariants:

- `UNKNOWN` must `STOP`.
- WRITE timeout, cancel and unclassified exceptions after possible dispatch must be `UNKNOWN`.
- Predispatch facts such as schema/unknown-tool/policy-deny are `KNOWN_FAILURE`.
- Successful output must pass output schema before entering transcript.
- Local does not replay the same invocation.

## 6. Public API

### 6.1 Separate static definition from a single Run

`Agent` retains identity, version, instructions, model, tools, output contract and provider-neutral options. `Agent.metadata` retains only bounded application annotations: it grants no authority and does not enter canonical Agent contract digest. Tool declaration retains only name, description and schema actually projected by all Provider adapters. Provider-specific capabilities must grow through typed option/capability, not pretend support through open metadata. Workspace root identity belongs to Product/application execution binding, not Agent annotations.

Supply `RunLimits` on each invocation:

```java
runner.start(agent, request, limits)
```

It includes hard limits on turns, tool calls, time, input/output characters, token/cost evidence and events. Host may impose tighter limits; Agent does not carry the user's current Run budget.

`AgentRequest` contains USER messages and request metadata only. `SessionId` belongs to Harness invocation, not Kernel request.

### 6.2 Evolvable ABI

Before 0.1 freeze, convert these growth-heavy aggregates from public record to final class + builder/factory:

- `AgentMessage`;
- `ModelCapabilities`;
- `ToolSpec`;
- `RunLimits`.

Truly closed small objects with stable value semantics can remain records: `AgentId`, `RunId`, `TurnId`, `MessageId`, `ToolCallId`, `ModelUsage`, cursor/head, and so on. Do not mechanically rewrite records to classes. `ToolResult` is currently a final class; execution result, result admission, loop advancement and `ToolResultPayload` each retain their own facts.

Current `AgentMessage` uses ordered `MessageContent`; Tool results use narrower `ToolResultPayload`. Production type existence does not mean Public 1.0 is frozen. Content changes still must prove order, authority, resource identity, bounds and lossless projection across actual message validation, Step digest, Session/Durable codecs and heterogeneous Provider adapters. Do not return to parallel proof-only models or introduce universal `ContentPart`.

### 6.3 Stable termination classification

Kernel `RunTermination` retains only stable causal classes:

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

Session, Context, Governance and other details are expressed by owning modules' `reasonCode`; Kernel enum does not know optional layers.

### 6.4 Events

Domains share a bounded event envelope. Kernel, Session, Approval, Attestation and Product define their own event codes.

Observers are always passive. Failures are isolated and cannot change reducer, dispatch or terminal result.

## 7. Kernel implementation

### 7.1 One physical module, two internal responsibilities

`longo-core` separates causal constraints from reference interpreter implementation.

1. **Contract-supporting semantics/mechanisms**: identity, transcript integrity, contract/final validation, possible-start evidence, UNKNOWN, exact Step binding, hard-bound/control/final linearization.
2. **Reference interpreter mechanisms**: `AgentLoopRunner`, `AgentLoopState.Phase`, sequential Tool batching, steer/follow-up queue policy, boundary waiting, semaphore/executor and event delivery.

`core.causal` and `core.interpreter` are both internal packages. The causal contract defines invariants for all interpreters. The reference interpreter chooses its reducer, phase graph and executor.

Do not introduce a complete Command/Effect algebra. Java debugging, stack traces and call paths remain direct.

0.1 supplies one reference interpreter in `longo-core`, not an interpreter plugin SPI.

### 7.2 Single causal committer

Harness cannot wrap an `AgentLoopRunner` that has already fully executed a Tool. The current reference interpreter therefore accepts one first-party `CausalCommitter`, at fixed non-chainable extension positions:

```text
commitToolIntent(assistant ToolCall message)
commitToolResult(ordered ToolResult message)
commitFinal(final assistant message)
commitContinuation(provisional candidate + runtime-owned feedback)
```

Direct execution uses a no-op committer; Harness uses a Session committer. This is not a generic hook and is not public to users.

Fixed order of the current reference interpreter:

```text
model terminal
-> validate closed status
-> validate complete response shape
-> preflight complete Tool batch
-> evaluate the single ToolAdmissionGate for every exact call
-> commit assistant ToolCall intent
-> dispatch call i
-> classify + validate result i
-> commit result i
-> next call
-> next model turn
```

Final path:

```text
complete model terminal without calls
-> output schema
-> local state transition validation
-> single FinalizationGate
   -> ACCEPT: commit final -> COMPLETED
   -> CONTINUE: atomically commit candidate + feedback -> next Step
   -> REJECT: REJECTED without accepted final commit
```

`FinalizationGate` determines whether a candidate may become the official final result and enter the authoritative transcript under ACCEPT/CONTINUE/REJECT. Provider text deltas are provisional display facts and may appear before the gate decision. REJECT must not treat that candidate as accepted final or commit it as such. A business that requires content to be invisible before approval must hide provisional observations at the Host display/publication boundary. Final gate configuration alone cannot imply output confidentiality or publication approval. The current contract is pinned by `AgentLoopRunnerConformanceTest.finalAdmissionBlocksTheCandidateFromTheFinalResult`.

### 7.3 Two fixed Kernel decision boundaries

Kernel permits only two single, non-chainable, non-rewriting Host gates:

```text
ToolAdmissionGate
  exact binding + JSON/schema + complete-batch limits 后
  assistant intent commit 与任何 handler dispatch 前

FinalizationGate
  final candidate/schema/state-transition validation 后
  ACCEPT/CONTINUE/REJECT 与任何 accepted final commit 前
```

Policy/Approval cannot be entirely wrapped inside the WRITE handler. If approval waiting crosses the outer Tool deadline, Kernel cannot prove that the business handler never started and would misclassify an approval failure before execution as `TOOL_OUTCOME_UNKNOWN`. Tool gate is therefore an unliftable causal seam proven by fault evidence. It exposes exact Kernel facts only, without Policy/Approval/Risk/Guardrail vocabulary. Exceptions, null and timeout uniformly fail closed as `HOST_FAILURE`.

## 8. Harness: Typed Extension Fabric + immutable Step composition

The first-principles definition of Harness is:

> **The runtime orchestration layer that assembles a minimal Agent Kernel into a working Agent Runtime.**

It is neither a larger Kernel nor just a Session wrapper. It composes capabilities through concrete typed seams, but is not a Plugin container:

```text
Product Host / explicit profile
  built-in + resolved Harness Extension faces + protocol adapters
                    ↓
Typed Harness
  Session / ToolProvider / ContextContributor / ToolExposurePolicy
                    ↓
Immutable StepComposition
                    ↓
Kernel
```

Harness knows the domain composition rules of specific contracts, not whether a capability comes from built-in code, Maven, Spring, Skill, MCP or A2A. ACP product edge consumes the public Native Agent/Product surface rather than masquerading as a Harness capability source. `HarnessExtension` is only a Package's typed Harness face. **Extension ≠ Capability ≠ Consumer.**

### 8.1 Harness responsibilities

- Concrete typed capability contracts, domain-specific composition rules, scope and step visibility.
- Distinct authority and composition algebra for PROVIDE, SELECT, PROJECT, DECIDE and OBSERVE.
- Generate immutable `HarnessStepSnapshot` before every Provider request, retaining exact schema/handler binding until the Tool batch settles.
- Two-level identity: Host-assigned `HarnessRuntimeIdentity` and dynamic Step digest.
- Compose `ContextContributor`, ordered `ContextProjector`, `ToolProvider` and Developer Preview `ToolExposurePolicy`.
- Determine Resource, Prompt and Agent delegation interfaces after independent adapter verification.
- Run inbox, steering/queued follow-up and capability refresh boundaries.
- `SessionId`, snapshot head/cursor/page, CAS append.
- Canonical conversation facts.
- Persist request USER messages first.
- Assistant ToolCall intent-before-effect.
- Ordered ToolResult/final settlement.
- Interrupted tail repair.
- Bounded history projection.
- Ephemeral context source/materialization.
- Single-writer conflicts and session commit uncertainty.
- Pass resolved, bound exact Tool and CONTEXT to Kernel; Kernel still owns ToolCall/ToolResult structural closure.

### 8.2 Harness non-goals

- Concrete MCP/A2A wire protocol, OAuth, stdio process, Docker/K8s/browser/LSP implementations.
- Freezing universal `ExecutionEnvironment` / `Sandbox` API without two independent consumers.
- Turning all domain concepts into Plugin, generic base interface or `Capability.execute(Object)`.
- String/Object service locator, universal `PluginContext`, generic event bus or waterfall middleware.
- Activation graph, generic dependency injection, reversible registration scope, graph lease or in-JVM unload.
- Arbitrary classpath scanning, package download, marketplace, semver solver, hot JAR or general bundle patch language.
- Describing ClassLoader/JPMS/Node VM as security sandbox.
- Silently refreshing capabilities during model request or Tool dispatch.
- Policy ALLOW/DENY semantics or Durable recovery policy.
- Automatically resuming a crashed Run.
- Automatically replaying unresolved Model or Tool.
- Exactly-once external effects.
- Durable retry/reconcile/compensation.
- Multi-writer merge or distributed lease.
- Auth, tenant and approval authority semantics, or UI and branch product semantics.

### 8.3 Harness Core and Harness Capabilities

```text
Product / resolved AgentProfile
             │
             ▼
 Extension Package/Harness Face ─► typed capability objects
             │                       built-in / skills / mcp / a2a
             ▼
       Typed Harness Services
             │
             ▼
            Kernel
```

`longo-harness` contains only:

- Session, Context assembly, Compaction and Inbox;
- proven typed service/contribution contracts;
- domain-specific composition validation, Runtime identity and Step digest;
- immutable Step snapshot and adapters composing Kernel `Agent`/`Tool`/model context.

`longo-extension` depends unidirectionally on Harness and contains only immutable descriptor, typed objects, Host-resolved artifact evidence and deterministic startup assembly. Harness does not depend on it.

Only independent artifacts contain:

```text
longo-skills
longo-web-search
longo-mcp
longo-acp
longo-a2a
longo-sandbox
longo-code
longo-browser
...
```

`longo-acp` also remains a separate artifact, but calls Product/Runtime surface rather than entering this Harness capability materialization path.

Prohibit `longo-harness -> MCP SDK + A2A SDK + Docker + K8s + Browser`. Correct dependency: `longo-mcp -> longo-harness -> longo-core -> longo-api`.

### 8.4 Five semantic verbs of Typed Step Fabric

```text
Typed Step seam
       │
       ├── PROVIDE：贡献 owned、bounded facts、options 或 exact bindings
       ├── SELECT：从 Host-approved immutable universe 中选择一个 exact binding
       ├── PROJECT：按明确不变量派生 consumer-visible view
       ├── DECIDE：在一个命名 causal boundary 执行 authority
       └── OBSERVE：只读 committed immutable facts
```

This is architecture taxonomy, not a requirement for six generic interfaces or a Plugin parent interface. Stable APIs are concrete domain contracts such as `ToolProvider`, `ContextContributor`, `ToolExposurePolicy`, `SessionStore` and `ToolAdmissionGate`. Ordinary business code holds explicit Java types; prohibit `Object get(String)`, `Map<Class<?>, Object>` and guessing casts through type erasure. Genuine typed decorators may exist within domains but do not imply universal middleware/wrapper roles.

Built-in and external implementations must use the same seam. Native tools, MCP tools and Jira Extension tools, for example, all implement `ToolProvider`; Harness does not branch by source. Scope also belongs to concrete contracts: Runtime, Session, Step and Invocation materialize in their own domains, not through arbitrary Extension access to a global mutable context.

### 8.5 Extension Package / Harness face delivery and two identity levels

```text
resolve Product/Profile plan
  -> Host resolves exact artifact bytes/source/digest
  -> construct application-owned typed capability objects
  -> validate all longo-extension/provider identities and bounds
  -> deterministic explicit startup assembly
  -> create Runtime Generation identity
  -> each Step materializes dynamic values into a new immutable snapshot
```

0.1 `HarnessExtension` is only an immutable Harness face of Extension Package: descriptor and explicit typed objects, without `ContributionType<T>`, `install(context)`, activation callback, dependency lookup, registry, event bus, reload, unload or sandbox. Product Host constructs and owns clients/resources. `ExtensionPackageManifest` expresses only package identity, API compatibility and named entrypoints. Entrypoint declaration does not imply discovery, activation, permission or authority. Host computes digest and source of `ResolvedExtensionArtifact`; Extension cannot self-certify provenance/trust. Verify complete input before mutating Harness builder to avoid partial composition.

Product Host assembles extensions through Harness typed interfaces. Extension packages cannot register new Harness authority entry points.

Identity has strictly two levels:

- **Runtime Generation**: a JVM/deployment created by Host, with native provider/policy/artifact identity frozen in domain-canonical ordering. Java bytecode or dependency changes require a new generation/process.
- **Step Composition Snapshot**: Context, Skill/MCP/A2A discovery, exact Tool schema/handler, policy and visible problems. Dynamic changes enter only the next Step. ACP protocol Session/control state is not Step composition.

In an embedded Spring application, updating native Java implementation requires redeployment. ClassLoader, JPMS and PF4J do not provide Longo permission isolation and are not part of its public API.

### 8.6 Capability interfaces and Step snapshots

Harness composes context, tools and exposure policies through these interfaces:

```java
interface ContextContributor {
    CompletionStage<List<ContextItem>> contribute(HarnessStepContext context);
}

interface ToolProvider {
    CompletionStage<List<Tool>> tools(HarnessStepContext context);
}

interface ToolExposurePolicy {
    CompletionStage<Set<String>> exposedToolNames(
        List<ToolSpec> tools, HarnessStepContext context);
}
```

`ContextProjector` is an ordered high-authority PROJECT seam. The current Product's Tool-loop guard, Provider continuation compatibility and Context compaction are three independent projectors. It may trim ordinary Context but cannot add, remove or replace the leading canonical SYSTEM or create SYSTEM elsewhere. Harness revalidates transcript after every projection and before final freeze. Optional Provider `StepProblem` enters digest and Durable evidence, retaining only stable code, Provider identity and bounded type summary without original exception message. `ToolExposurePolicy` is a Developer Preview monotonic PROJECT seam, already in explicit `HarnessExtension.Builder`, but not automatically granted to any Extension by a generic contribution registry.

`HarnessStepContext` contains only bounded facts such as session/run/step identity, request metadata and deadline/cancellation, not a service locator. Capability providers own their protocol clients/backends. Harness builder registrations are borrowed by default; closing Harness does not implicitly close host-shared clients.

Before each Provider request:

```text
bounded closed session history
+ current user request
+ ContextContributors
+ Harness-owned Agent ToolProvider（投影 Agent static tools）
+ external/bundled ToolProviders
    -> validate bounds / duplicate names / schemas
    -> every exposure policy sees the same complete ToolSpec universe
    -> intersect KEEP/HIDE results; preserve original order/exact bindings
    -> bind Host Runtime Generation identity
    -> immutable HarnessStepSnapshot + retained exact Tool objects
    -> exact ModelRequest
```

Invariants:

- Snapshot records Runtime Generation, provider identity/revision/artifact, Tool READ_ONLY/WRITE, timeout and dynamic value digest, without persisting dynamic payloads by default.
- Provider-visible schema is the same exact `Tool` object's schema used by this Tool batch.
- Live Skill/MCP/A2A refresh affects only the next Step; native handler changes only with a new Runtime Generation/process.
- Duplicate model-visible names, limit violations or required provider failures fail closed before Model dispatch.
- Optional contribution can degrade only through Host registration's explicit `optional*` verb, never producing a half snapshot.
- Context uses `CONTEXT` authority; Skill/Resource/Repository text cannot promote it to `SYSTEM`.
- Exposure policy cannot add/rename/rewrite/reorder/wrap/execute Tool. Failure, null or names outside universe must fail closed.
- Remove hidden Tools from both ModelRequest and Step executable binding. Future tool search can warm selection in Step N so an exact Tool appears normally in Step N+1, but cannot create a hidden dispatch bypass with `tool_call(name)`.

### 8.7 Authority and composition semantics

There is no `on(String, Object)` or generic waterfall. The domain owner must choose and freeze an explicit contract:

- PROVIDE contributes only its own facts/options/bindings.
- SELECT chooses one exact binding from a Host-approved immutable universe; no last-one-wins.
- PROJECT revalidates owner invariants at every step; monotonic projection may only narrow the view.
- DECIDE defines fail-closed aggregation.
- OBSERVE sees committed facts only.
- Kernel causal gate remains a single non-chainable Host boundary, not extension middleware.

This is authority taxonomy, not a universal global bus. Existing transforms such as ContextProjector must be concrete, authority-preserving, deterministically ordered domain contracts; they do not create a generic Transformer primitive. Governance continues to aggregate policy internally and supplies one exact typed gate to Kernel.

### 8.8 Trust and execution location

| Category | Execution location | Rule |
|---|---|---|
| Trusted native artifact | JVM in-process / startup | Same permissions as process; explicitly depended on and assembled by Host |
| External capability | process / MCP / A2A / protocol | Trusted adapter projects typed services; remote side cannot obtain JVM runtime context |
| Product protocol peer | ACP / first-party App Server | Calls public Product/Runtime surface only; protocol Session does not become Kernel/Harness Session |
| Agent-generated code | isolated process/runtime | inspect/generate/test/replace generation; must not enter shared JVM by default |

Capability contract, artifact source, Host-computed provenance, trust decision and execution location are separate facts. ClassLoader/JPMS may serve as loading/namespacing mechanisms only, not security boundaries.

### 8.9 AgentProfile

`AgentProfile` is a Product-owned composition manifest, not a Kernel/domain model. It selects native artifacts, protocol sources, configuration references and provider, with no executable code. 0.1 Host consumes a resolved plan. Do not freeze bundle/patch language, dependency solver or dynamic loader before at least two Product combinations and a real upgrade case.

### 8.10 Interface conditions for Resource, Prompt and Agent delegation

Resource, Prompt and Agent delegation belong to Harness. Public Java interfaces require verification of equivalent behavior by different adapters.

- Resource: local/Skill bundled + MCP must prove discover/read/lazy/bounded, without automatic Context injection.
- Prompt: local template + MCP prompt must prove explicit activation/rendering, without silent promotion to SYSTEM.
- Agent delegation is not a current public capability; this version does not claim its protocol implementation.

The MCP adapter verifies the `2026-07-28` protocol for stateless request metadata, `server/discover`/version negotiation, distinct Tools/Resources/Prompts authority, deterministic/cacheable listing, `subscriptions/listen` and MRTR `input_required`. Roots, Sampling and Logging were deprecated in that revision; new implementations must not freeze Harness seams based on them. Older-server compatibility belongs only to versioned adapters. MCP Tasks is an independent protocol extension and does not merge with A2A Task or CompileFlow Durable into a generic Task abstraction.

The current opt-in, unpublished `longo-mcp-conformance` uses Java 17 to directly drive a pinned official TypeScript SDK v2 stdio peer, verifying live wire shapes for envelope/discover, three primitive categories, cache, MRTR state integrity and subscription-scoped change. Resource/Prompt interfaces require local/Skill + MCP heterogeneous projection, bounded catalog, next-Step snapshot and interaction/possible-dispatch matrix before freeze.

Execution substrate freezes the owner only, not the interface. Code's Host/OCI command mechanisms remain owned by closed `CommandRunner` facade. Extract a Harness seam only after a second independent consumer such as MCP stdio, Terminal or Browser proves shared filesystem/process/workspace invariants.

### 8.11 Canonical Session is not Model Context

Canonical Session is the full append-only conversation; Model Context is a bounded projection for each Run:

```text
fresh SYSTEM from current Agent definition
+ bounded closed conversation tail
+ current USER request
+ ephemeral CONTEXT
```

Constraints:

- Never refuse Session open because `maxInputMessages` is small.
- `maxInputMessages` bounds only one projected model request.
- Default materializer reads a bounded snapshot suffix rather than scanning the entire 100k history.
- Tail cut must not leave orphan ToolResult or lose ToolCall while retaining its result.
- Repair unresolved tails before projection.
- Dynamic context does not enter canonical conversation by default. Hosts needing audit record provenance/digest or separate snapshots.
- Untrusted repository instructions use `CONTEXT`, never upgraded to `SYSTEM`.

0.1 does not call an LLM for automatic summary by default. Compaction is an optional Harness materializer/provider, not Kernel contract.

### 8.12 Crash-safe transcript algorithm

Normal path:

1. CAS append USER request.
2. Call model.
3. Fully validate status, ToolCall identity/schema and batch bounds.
4. CAS append assistant ToolCall message before any handler.
5. Execute Tools in provider order by default.
6. Immediately CAS append the corresponding ToolResult when each result is produced.
7. Only successfully settled prefixes can affect the next step.
8. Send the next model request only after all results close.
9. CAS append final message after final gate acceptance.

Reopen rules:

- Assistant ToolCall without matching result: append synthetic `TOOL_OUTCOME_UNKNOWN` results in original order.
- Synthetic text explicitly says execution may already have occurred; do not blindly retry.
- After repair, append/return interrupted terminal fact and stop.
- Harness calls no model during reopen.
- Explicit user submission to continue/check status is a new request, new Run and new model decision.
- Lost append response returns `SESSION_OUTCOME_UNKNOWN`/host failure. Caller inspects exact message ID + snapshot; Harness does not blindly retry append.

With whole-batch intent, a crash may mark later calls that have not actually dispatched as UNKNOWN. This is the conservative property of the minimal design. If real product evidence requires more precise `NOT_STARTED`, Harness can add an internal per-call start fact, but cannot downgrade uncertainty to nonexecution by guessing.

### 8.13 Storage contract

Minimal `SessionStore` must support:

- stable `head(sessionId)`;
- snapshot-bound paged/suffix read;
- `append(sessionId, expectedVersion, entries)` CAS;
- return exact new head;
- distinguish known uncommitted rejection from possibly committed exception;
- atomic single append;
- contiguous entry sequence and fail-closed message/call identity.

The local file adapter performs file `force`, atomic move and directory `force` on filesystems supporting directory channels. Directory force failure is returned as possibly committed; blind retry is forbidden. The default Windows JDK provider exposes no equivalent directory synchronization primitive, so it promises atomic visibility only, not power-loss directory durability. For that guarantee choose a proven filesystem or PostgreSQL/Durable backend.

File and PostgreSQL backends belong to Harness provider modules. Kernel API does not depend on databases.

### 8.14 Provider edge: three support tiers, one semantic owner

CompileFlow freezes only the thin `AgentModel` request/response/stream boundary, not a Universal Provider Runtime. Provider support is divided into:

1. Tier A Native Fidelity: direct official SDK use only when correctness/product fidelity evidence exists. First implementation is OpenAI Responses, preserving opaque continuation, stable ToolCall identity, indexed stream and explicit usage.
2. Tier B Ecosystem Coverage: Spring AI `ChatModel` is an optional long-tail/Java ecosystem bridge; no `ChatClient`, Advisor, ToolCallingAdvisor, Memory or Spring-owned Tool loop.
3. Tier C Bring Your Own: application implements `AgentModel` directly without either framework.

Official SDKs and Spring AI own transport/mapping mechanics only. Spring AI adapter itself does not retry; to claim exact single-dispatch causality, injected `ChatModel` and underlying provider client must also explicitly disable retries. Tool execution, Session, Context, Governance, Durable, terminal authority and post-dispatch `UNKNOWN` remain owned by CompileFlow. Removing Spring AI reduces Provider coverage only, not Runtime semantics. Dynamic Tool Search belongs to bounded retrieval by Harness `ToolProvider` before Step materialization; do not introduce a second registry through Advisor.

## 9. Governance: exact invocation

### 9.1 Owner

Governance owns:

- exact Tool invocation + run/turn/call/request context policy;
- approval, grant, expiry, actor and tenant;
- admission manifest for deployment admission of allowed Agent contracts;
- Step attestation/audit based on canonical Agent contract and `HarnessStepSnapshot.digest()`;
- security-specific finalization;
- persistent evidence of failure and uncertainty.

It does not write risk, capability or approval policy into Provider-facing `ToolSpec`.

### 9.2 Composition

- Product input admission: when real Product requirements need it, use an explicit typed Host gate before invoking Kernel. There is no unimplemented generic InputGuardrail API.
- Tool policy/approval: Governance composes all exact-call authority into one `ToolAdmissionGate`. Kernel invokes it once after schema/limits, before intent/dispatch; no middleware chain.
- Output policy/verifier: compose into one `FinalizationGate`.
- Passive audit: subscribe to domain events or persist Step attestation without copying Step truth or changing control.
- Durable approval: map to CompileFlow Wait/Trigger in Durable lowering, not a Local future masquerading as durable state.

Kernel sees only composed Tool and one named finalization gate, not a middleware registry.

## 10. Durable: Process-native execution

### 10.1 Current authoritative facts

CompileFlow Durable accepts and implements this model:

- Effect is Action execution semantics in Process Definition.
- `ActionExecution.REPLAYABLE | EFFECT` belongs to Action in definition.
- `EffectPolicy` owns `manual | retry | reconcile`, attempt, delay, recovery deadline and reconcile Action.
- Process may resolve a closed `EffectRecoveryPlan` from deterministic state before occurrence issue; Kernel freezes the resolution once with that occurrence.
- Runtime resolves Action directly from the corresponding Process definition.
- Agent Durable uses a bundled TBBPM `ProcessDefinition.Classpath`. Start resolves it and CompileFlow registers the exact Local Process by definition digest. BPMN/TBBPM frontend differences do not enter Agent runtime protocol.

### 10.2 Correct lowering

Durable module uses one immutable bundled `durable-agent` Local Process definition. Each Start atomically resolves explicit classpath definition, registers it by content address and creates Run. Inputs are `DurableAgentDeployment` (Agent, borrowed Harness, finite Model/Tool/policy universe and Host provenance) and `AgentRequest`. Run persists only semantic binding digest and serializer-safe frame; no new Process definition for every Agent, Tool set or request:

```text
deterministic prepare/admit/reduce/finalize steps
    -> Action execution="replayable"

Harness Step materialization
model request
generic external Tool call（包括外部 read）
external FinalizationGate decision
    -> Action execution="effect"
       + occurrence-frozen EffectRecoveryPlan
```

Key constraints:

- `EffectKind.READ_ONLY` **cannot automatically map** to `ActionExecution.REPLAYABLE`; an external read may be nondeterministic, billed, rate-limited or time-dependent.
- Provider defaults to `EFFECT + manual`; automatic recovery requires an exact `DurableModelBinding` with explicit evidence-backed reconcile/retry policy.
- Tool defaults to `EFFECT + manual`; only `DurableToolBinding` may declare retry/reconcile.
- Purely local deterministic actions with no external dependencies use `REPLAYABLE` only when lowering explicitly proves them.
- Recovery policy does not flow back into base `Agent`/`Tool`. Replayable transitions resolve closed plans from exact Model/Tool binding respectively, frozen by Kernel at occurrence issue.
- Tool batch structural validation is replayable. When no Host gate exists or the batch has no executable calls, admit directly; only real external admission creates an Effect.
- All Tools share one Tool Effect topology; no second registry, static policy route or per-Tool Process branches.
- CompileFlow stored Process freezes resolved source. Semantic change to Local source creates new definition digest/process identity. Only managed catalog publication explicitly uses `ProcessRef.Version`. Deployer owns historical retention of application implementation.
- Worker injects `metadata="effectId"`. Retry and reconcile use the same stable idempotency key.
- Normal successful Tool result and reconcile-confirmed result use the same output schema validator. UNKNOWN crosses out of Effect into CompileFlow recovery.
- Tool executor is a synchronous application adapter with cooperative deadline; forcibly killing Java threads cannot be packaged as a guarantee.

### 10.3 Static binding identity and dynamic Step truth

Durable must preserve facts that change at two distinct rates:

- `DurableAgentBindingIdentity`: digest covers Harness semantic capability digest, Agent contract, complete Model universe, each Tool's provider/revision/source artifact/implementation/contract/policy digest and Host-provided application deployment artifact digest. Runtime Generation is retained only as diagnostic provenance.
- Internal `DurableAgentFrame`: binding digest, current committed `DurableStepEvidence`, portable reducer state, Run/deadline/request context and current occurrence state. Content is retained in immutable content storage.
- Process holds only compact `DurableAgentContinuation`. External observation, observation time and final continuation each have durable receipts; recovery reads receipts first, without reinterpreting existing observations based on the current clock.

The first and each subsequent Provider Step executes `prepareStep → materializeStep(effect) → admitStep → provider(effect)`. Context, effective conversation, visible Tool subset, selected Model and options may change within static universe. Materialization commits portable Step evidence first; replay does not reread mutable sources for committed Steps. Each action verifies persisted binding digest before dispatch and fails closed if historical semantic deployment/action bean is unavailable. Same-named current Model/Tool/Provider cannot substitute for historical binding; later Runtime Generation with the same semantic capability digest may recover. CompileFlow exact stored Process/source remains Durable Kernel identity. Agent binding identity is a Host deployment contract, not Process identity or automatic JVM bytecode fingerprint.

### 10.4 Boundary with Harness

Canonical state of Durable Run exists only in CompileFlow Durable:

- Do not recover Process from Session.
- Do not let Harness and Durable dispatch the same Tool.
- Start/progress/terminal may be projected into Session or product events, but projection failure does not change Process truth.
- Users send Wait Trigger or new commands through Product/Integration rather than changing Kernel state directly.

Current Preview freezes semantic deployment binding for Run and rematerializes dynamic Context/Tool/Model/options at each Provider Step boundary. Later Runtime Generation with equivalent capabilities may recover. Durable Tool gate returns three closed states. `REQUIRE_APPROVAL` freezes exact call, enters CompileFlow Wait and completes with one-shot WaitToken. It does not wait for people inside policy Effect. Dynamic materialization is Effect evidence, not rerunning external contributors in replayable Action.

A replayable reducer first locally validates schema/state and freezes the final candidate. `finalizationEffect` calls the gate from historical deployment with manual recovery and commits only the closed decision. `reduceFinalization` applies `ACCEPT/CONTINUE/REJECT` without I/O. Gate object is not persisted; failure/timeout does not fabricate a decision; `CONTINUE` commits candidate and Runtime feedback then returns to next Step materialization.

`longo-durable` qualification requires same-candidate PostgreSQL Kernel crash/race matrix, cross-version CI, end-to-end Agent facade database crash matrix, protected Product mapping and crash/reconnect for approval tokens, historical deployment/definition/binding retention fixtures and actual business transaction verification. Until the declared gates are completed, it remains **Preview / outside the release reactor**. See [Durable conformance](../reference/DURABLE_CONFORMANCE.md) for scope and entry points.

## 11. Harness capabilities, orthogonal semantics and Product

| Capability | Semantic owner / implementation | Harness responsibility |
|---|---|---|
| Provider adapters | versioned adapter | Select/bind `AgentModel`; adapter explicitly maps closed status |
| Skills | `longo-skills` | Skill remains a domain object; Harness composes Context/Tool |
| Web Search | `longo-web-search` (incubating) | Source/evidence owner contributes exact Tools; Host retains network authority, credentials and adapter selection |
| MCP | `longo-mcp` | Trusted client adapter projects protocol capabilities into typed services |
| ACP product interoperability | `longo-acp` | Editor/client calls Native Coding Agent through versioned protocol; ACP Session explicitly maps to Host-owned Native Session, never contributes delegation endpoint |
| Sandbox | Code or other capability-owned backend | Owner in Harness execution domain; no universal seam frozen before second consumer |
| Code | `longo-code` | Contributes constrained code tools and context, not extensions to Kernel loop |
| Governance | `longo-governance` policy owner | Harness calls at exact point and consumes decision |
| Durable | CompileFlow recovery owner | Harness exposes stable causal inputs; Durable may drive as alternative host |
| OTel | observation adapter | Consumes bounded events only, does not define domain schema in reverse |
| Credentials/auth | host service + Governance | Harness consumes authorized resolver; Product does not inject secrets into prompt metadata |

No formal public "Product Layer" framework. Product may be CLI, IDE, Spring service, app server or enterprise platform; it owns complete Native Agent, UX, trust decisions, installation source, `AgentProfile`, application resources and Runtime Generation. Profile is declarative composition manifest, not domain model or executable plugin. If dynamic loader appears in the future, it is a separate Product Host engineering concern, not entering Harness/Kernel contract in reverse.

## 12. Runtime and resource boundaries

| Scenario | Architectural answer |
|---|---|
| 100k message session | Harness suffix projection; Kernel sees only current bounded context |
| image/file/audio/resource | Verify end-to-end content contract; adding fields to `AgentMessage` is insufficient, Provider adapter fails closed on unsupported/lossy projection |
| New Provider finish reason | Adapter maps UNKNOWN, Kernel fails closed |
| reasoning/private continuation changes | Opaque evidence/continuation, never control semantics |
| Exact path/network policy | Governance exact invocation, no ToolSpec mutation |
| Durable approval | Durable Wait/Trigger or Governance store, no Kernel thread blocking |
| idempotency/reconcile | Durable EffectPolicy/Application, not base Tool |
| Distributed Session writer | Productize Harness backend/lease; CAS conflict fails closed |
| crash-safe background agent | Choose Durable host, not a stronger Harness promise |
| Non-JSON Tool protocol | Verify independent payload contract for actually supported Tool input forms; no universal part mixing message content with Tool arguments |
| MCP/Skill/Agent discovery changes during execution | Next Step snapshot only; current Step retains original schema/exact handler |
| Invalid Extension package/profile | Validate fully before changing builder; no partial composition |
| native provider/code changes | Create new Runtime Generation/process; no in-place JVM hot swap |
| Third-party/Agent-generated extensions | process/protocol or isolated generation; implementing a Java interface does not create a sandbox |
| Durable recovery under new version | Verify runtime/artifact/contract/binding identity; same-named new provider is not historical binding |

## 13. Required fault matrix

| ID | Injection point | Required result |
|---|---|---|
| M1 | unknown raw finish reason | no Tool/no final, MODEL failure/unknown |
| M2 | output limit response contains ToolCall | Tool body 0 invocations |
| M3 | model synchronous untyped exception after possible dispatch | MODEL_OUTCOME_UNKNOWN |
| M4 | adapter explicit known failure | MODEL_FAILURE |
| T1 | WRITE timeout/cancel/throw after dispatch | UNKNOWN + STOP |
| T2 | input/output schema invalid | fail closed before body/before result enters transcript |
| T3 | crash after first multi-call settles | retain first, repair remaining as UNKNOWN, no replay |
| H1 | crash after assistant intent commit before Tool | reopen UNKNOWN, no automatic body execution |
| H2 | crash after Tool business commit before result append | reopen UNKNOWN, no duplicate business write |
| H3 | Session append response lost | return commit unknown, reconcile by ID/snapshot |
| H4 | projection cut enters Tool batch | output retains call/result closure |
| H5 | 100k session + 4k model context | bounded read, session can continue |
| G1 | policy/approval exact args change | reevaluate exact invocation, do not trust ToolSpec risk |
| D1 | Durable external read crashes | no automatic replay based on READ_ONLY unless explicit policy |
| D2 | Durable WRITE outcome unknown | manual/retry/reconcile according to Process EffectPolicy |
| D3 | Harness and Durable both enabled | assembly rejects dual canonical executors |

See [release criteria](../reference/RELEASE_CRITERIA.md) for release acceptance.
