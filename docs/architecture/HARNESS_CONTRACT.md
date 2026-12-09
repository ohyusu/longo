# Longo Harness Contract

English | [简体中文](HARNESS_CONTRACT.zh.md)

> Status: Normative
> Architecture source: [Longo architecture](LONGO_ARCHITECTURE.md)

## Mission

The Harness composes typed capabilities and manages Sessions around the closed,
minimal Kernel to form a native Agent runtime.

The canonical backbone is Product -> Harness -> Causal Kernel. Capability
modules connect to the Harness as an implementation plane. Governance and
Durable remain orthogonal authority and recovery owners. Profile, Native
Extension delivery, composition, and Typed Extension Fabric are a manifest,
artifact, operation, and design law respectively; they are not additional
runtime layers.

It owns concrete capability contracts and deterministic Step materialization.
It is not a Plugin container, service registry, dependency-injection runtime,
or bytecode loader. Governance owns policy authority. CompileFlow Durable owns
automatic crash recovery. Product Hosts own dependency resolution, profiles,
deployment generations, UX, trust decisions, and every application resource
they explicitly construct unless an API visibly transfers ownership.

The Kernel MUST NOT depend on a Harness or Extension-delivery type. The Harness
MUST NOT depend on the native Extension delivery module.

The allocation rule is: Product chooses; Harness composes; Kernel guarantees;
Capabilities implement; Governance authorizes; Durable recovers.

## Harness-owned invariants

The Harness MUST own:

1. Session identity, canonical conversation, optimistic append, and bounded
   history materialization;
2. the distinction between retained Session history, subject to its store's
   capacity, and the independently bounded model request;
3. Context materialization with `CONTEXT`, never implicit `SYSTEM`, authority;
4. concrete typed capability contracts, their domain-specific composition
   rules, scope, and Step visibility;
5. one immutable `HarnessStepSnapshot` before each Provider request;
6. exact schema/handler binding retention through the corresponding Tool
   batch;
7. model/tool run control, inbox, steer, and follow-up composition above the
   Kernel;
8. assistant ToolCall intent persistence before any Tool dispatch;
9. ordered settlement persistence and interrupted-tail structural repair;
10. fail-closed handling of Session append uncertainty and composition
    conflicts.

`SessionStore.page` reads a fixed snapshot in pages of 1–100,000 entries. `append` compares the expected version and atomically appends contiguous entries; it returns a bounded `SessionCommit` (new head, previous version and appended count), not the full history. Duplicate message IDs in one Session reject the entire append with `session.duplicate-message-id`, even if their contents are identical; the same identity may occur in different Sessions. An empty append still checks the expected version and creates no new facts. Capacity exhaustion rejects an append instead of silently evicting history. The file and PostgreSQL stores each allow at most 64 MiB and 100,000 entries per Session. `InMemorySessionStore` defaults to 1,024 Sessions, 100,000 entries and 67,108,864 approximate payload accounting units across all Sessions. Its accounting includes UTF-16 code units and raw embedded bytes, not measured heap usage or serialized bytes. These are storage limits, not model input budgets.

An interrupted invocation MUST NOT be replayed automatically. On reopen, Harness uses the persisted `ToolDispatchPlan` to repair the unfinished batch. If the first unresolved call is dispatchable, unresolved calls in its group receive `TOOL_OUTCOME_UNKNOWN`; later calls receive `TOOL_NOT_STARTED`. If that call is not dispatchable, all remaining calls receive `TOOL_NOT_STARTED`. Missing or invalid plans are rejected. Reopen stops after repair, without calling the model or tools. A known remote operation identity may be queried or resubscribed through its protocol adapter; an unknown initial send outcome may not be blindly resent.

## Typed Extension Fabric law

Everything above Kernel correctness invariants SHOULD be extensible through a
stable, concrete typed seam. "Fabric" is a design law, not a common Plugin
interface.

Every Step seam MUST declare one explicit semantic verb and its composition
law:

1. **PROVIDE** — contributes owned, bounded facts, options, or exact bindings;
2. **SELECT** — chooses one exact binding from a Host-approved universe;
3. **PROJECT** — derives a consumer-visible view under named invariants,
   including monotonic narrowing;
4. **DECIDE** — applies one named authority at one causal boundary;
5. **OBSERVE** — sees committed immutable facts but cannot mutate execution.

These Typed Step Fabric verbs are semantics, not generic base types or five new
Runtime layers. Public APIs use names such as `ToolProvider`,
`ContextContributor`, `ToolExposurePolicy`, and
`HarnessStepAdmissionGate`, never `Capability<Object, Object>` or
`PluginContext`. A genuine domain decorator remains possible only as a named,
typed contract with explicit authority and deterministic order; it does not
justify a universal wrapper or middleware role.

Built-ins and external implementations MUST use the same typed capability
contract. Harness business code MUST NOT branch on whether a contribution came
from built-in Java, a Maven artifact, Spring, Skill, MCP, or A2A. ACP is a
Product interoperability edge and does not project itself as a Harness source.

A typed Java seam defines the production boundary; it does not require the
source artifact behind a trusted adapter to be Java. Declarative packages and
remote/protocol results may materialize through that seam after their own
identity, authority, and validation rules pass. The Harness MUST NOT erase
those distinctions into a generic Plugin or artifact executor.

## Minimal supported capability seams

The following typed interfaces define the supported composition boundaries and their maturity:

- `ContextContributor` for bounded ephemeral context;
- `ContextProjector` for a trusted, high-authority, authority-preserving model-context view; remote
  or untrusted adapters do not receive this seam by default;
- `ToolProvider` for dynamic exact executable tools;
- `ToolExposurePolicy` as a Developer Preview, fail-closed monotonic PROJECT
  seam over the complete Tool declaration universe;
- Session store/materialization contracts;
- one non-rewriting Step admission gate at the fully frozen boundary.

Agent static tools MUST first project through the Harness-owned first-party
`ToolProvider`; they use the exact materialization, bounds, conflict, identity,
and snapshot rules as external or bundled providers.
Each Provider request receives a new immutable Step snapshot. A live Skill,
MCP, policy, or configuration change affects only the next Step.

An ordered `ContextProjector` may reduce or reorder ordinary model context but
MUST NOT add, remove, or replace the canonical leading `SYSTEM` message, and
MUST NOT place `SYSTEM` anywhere else. The Harness revalidates every projected
transcript and the final effective conversation even when no projector is
registered. Optional-provider problems may be digested and persisted as
Durable evidence, so their public message contains only a bounded exception
type summary, never the provider exception message.

Every `ToolExposurePolicy` receives the same complete immutable `ToolSpec`
universe after Tool providers settle. Policies compose only by set
intersection; they cannot add, rewrite, rename, reorder, wrap, or invoke a
Tool. Retained declarations preserve the exact `ResolvedTool` binding and
source order. Hidden Tools are absent from both the Provider request and the
Step executable set. Policy failure or an output name outside the universe
fails the Step closed. Progressive discovery may warm a bounded Session-local
selection for the next Step, but MUST NOT dispatch a currently hidden Tool
through a bridge name.

Resource, Prompt, and Agent-delegation signatures MUST remain unsupported until
independent adapters demonstrate the same contract. Execution-substrate ownership
is fixed in the Harness capability domain, but no universal
`ExecutionEnvironment` or `Sandbox` API may freeze before independent consumers
prove shared filesystem/process/workspace invariants.

## Harness Extension delivery law

A `HarnessExtension` is one immutable Harness face of an Extension package,
containing:

- an author-declared logical id and version;
- ordered concrete typed capability objects;
- a separately Host-resolved immutable artifact digest and source.

It is not a capability, a service superclass, or a runtime context. Its 0.1
surface MUST NOT expose install/activation callbacks, dependency lookup,
registries, event buses, reload, unload, or sandbox claims.

The Host retains ownership of objects it supplies to a Harness builder or
`HarnessExtension.Builder`. Closing the Harness MUST leave Host-shared model,
MCP, sandbox, browser, and remote Agent clients open. Extensions receive only
the lifecycle authority their typed contracts grant.

The Harness MUST NOT expose `ContributionType<T>`, a generic plugin context,
a service locator, or a plugin-defined authority registry. Package and Product
code cannot add Harness or Kernel authority points.

Host-resolved artifact evidence overrides provider self-assertion. Extension
metadata cannot assign its own trust; Governance and Product policy own trust.
Invalid extension profiles MUST fail before partially mutating the Harness
builder.

## Authority law

Different authority requires a different typed seam:

- Context is Host-injected ephemeral information.
- Tool is model-invoked executable behavior under Host policy.
- Resource is discoverable/readable data, not automatically model-visible.
- Prompt is explicitly activated/rendered instruction or workflow content.
- Remote Agent is an asynchronous delegation lifecycle, not intrinsically a
  Tool.
- Execution substrate is Host/Governance-selected infrastructure, not
  model-visible authority.

The Harness MUST NOT expose `on(String, Object)`, Object payloads, generic
waterfalls, arbitrary middleware, string-keyed lookup, or
`Map<Class<?>, Object>`. Extension code cannot bypass Kernel validation or
Governance through an ordinary hook.

## Scope and lifecycle law

Runtime, Session, Step, and Invocation scope are first-class domain semantics.
The relevant typed contract determines when a capability is materialized. A
global mutable Extension singleton or locator is forbidden.

The Product Host owns native application lifecycle and Runtime Generation.
Dynamic protocol capabilities may refresh at a Step boundary through their
typed providers. The 0.1 Harness owns no generic activation graph,
registration scope, graph lease, or unload lifecycle.

Untrusted capabilities enter through a trusted adapter over MCP, A2A,
process isolation, or another explicit protocol. ClassLoader, JPMS, or PF4J
boundaries MUST NOT be described as security sandboxes.

## Runtime and Step identity law

Every `HarnessStepSnapshot` MUST carry:

1. a `HarnessRuntimeIdentity` for the exact Host-created JVM/deployment
   generation and domain-canonical native provider/policy identities, including
   the exact Step-admission semantics;
2. a deterministic Step digest built from the single canonical frozen Provider
   request evidence projection plus dynamic Context provenance, exact executable
   Tool bindings, selected Model binding, and materialization problems. Typed
   `ToolResultFact` and Provider continuation facts are request evidence and
   MUST NOT be omitted by a second hand-maintained conversation projection.

`Agent.metadata` contains non-semantic application annotations. It neither
grants authority nor participates in the canonical Agent contract digest.
Open Tool declaration metadata is not exposed: no current Provider adapter has
an end-to-end semantic projection for it. Future Provider-specific features
must grow as typed capabilities/options and join canonical request evidence.
Workspace-root identity belongs to Product/application execution context,
never to Agent annotations.

Native code/dependency changes create a new Runtime Generation. Dynamic
capability values change the next Step snapshot. The rule is **hot composition,
not hot bytecode**.

A provider id/revision identifies executable semantics, not merely configuration
labels. If native handler behavior changes without a dynamic value represented in
the Step snapshot, the provider revision or Host Runtime Generation MUST change.
The Harness intentionally does not hash Java handler objects or bytecode.

Durable execution may record runtime, contract, provider, artifact, binding,
configuration, and execution-world identity. Identity recording does not
authorize replay. If a historical binding is unavailable or incompatible,
recovery fails closed instead of substituting a current same-named provider.

## Content projection freeze law

The Harness materializes the production ordered `MessageContent` algebra and
the narrower `ToolResultPayload` algebra. These are distinct authority
boundaries; neither is a universal content hierarchy.

Any promoted content contract MUST preserve ordered content identity, explicit
role/authority, bounded materialization, and exact Step digest inputs. Resource
resolution, authorization, fetching, expiry, and cleanup belong to an explicit
Harness capability or Product/adapter owner; Kernel message parsing MUST NOT
perform hidden I/O.

Provider adapters MUST reject unsupported or lossy projections rather than
silently dropping, reordering, stringifying, or dereferencing content. The
Harness MUST NOT expose a universal `ContentPart`, Provider SDK union, MIME-only
authority, or arbitrary map. Content changes must preserve order, identity, authorization, bounds and lossless projection across codecs and provider adapters.

## Runtime identity and resource lifetime

An active Step retains exact executable bindings. Dynamic contributions affect
the next materialization only. Native implementation changes require a newly
constructed runtime. The Host owns resource lifetime and deployment identity.

HarnessRuntimeIdentity and the Step digest describe composition and Step truth,
not the complete deployment. Durable execution requires the original executable
binding and must not substitute a different implementation during recovery.

Skill resources do not grant execution authority. In-process Java capabilities
are trusted objects; untrusted executables require an isolated boundary.

## Protocol and module law

Harness Core MUST NOT depend on Skill, MCP, ACP, A2A, Docker, browser, LSP,
Code, Extension delivery, Governance, Durable, or Product implementations.
Protocol/backend nouns MUST NOT leak into public capability contracts.

Skills, MCP, and A2A project their distinct primitives through capability
adapters; they do not compete with or become the Typed Extension Fabric. ACP
instead adapts an editor/client protocol to public Product/Runtime surfaces.
An external Agent remains an A2A delegation capability and MUST NOT replace the
Native Agent execution path `Product -> Harness -> Core`.

## Profile law

Product owns its resolved configuration, including native artifacts, protocol sources, model providers and configuration references. This configuration is not a Kernel domain object or an executable plugin, and no public `AgentProfile` type is required.

The 0.1 Host consumes an already-resolved profile. A generic dependency solver,
bundle patch language, marketplace, automatic package installation, and
in-JVM hot loader are deferred until independent Product evidence justifies
them.

## Admission rule

A concept may enter Harness Core only when all answers are YES:

1. **Runtime-wide** — it coordinates Session/Step or multiple capabilities.
2. **Protocol-neutral** — no concrete protocol/backend noun leaks.
3. **Authority-stable** — its control semantics remain stable for five years.
4. **De-duplicating** — independent capabilities/products would otherwise
   duplicate the same semantic.

One implementation stays module-local. Two independent implementations may
justify a first-party collaboration seam. A third heterogeneous implementation or stable
external authority boundary is required before freezing a supported seam.

Independent authority, ownership, or change cadence is evidence that two
concerns should not be forced into one seam; it is not sufficient evidence to
publish a new seam. The runtime-wide, protocol-neutral, authority-stable, and
de-duplicating tests above still apply.

## Compatibility law

Kernel API is Compatibility Ring 0. Harness concrete capability contracts are
Ring 1 and version independently. Extension package delivery and capability
adapters are Ring 2. Product loaders, manifests, and deployment machinery are
Ring 3 until separately promoted.

Changing a capability's semantic contract requires a contract version change;
an Extension version string cannot hide incompatibility. Changes to these
invariants require corresponding contract and regression-test updates.
