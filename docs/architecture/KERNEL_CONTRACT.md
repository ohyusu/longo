# Longo Kernel Contract

English | [简体中文](KERNEL_CONTRACT.zh.md)

> Status: Normative
> Engineering law: [Architecture & Engineering Principles](ARCHITECTURE_PRINCIPLES.md)
> Architecture source: [Longo architecture](LONGO_ARCHITECTURE.md)

## Mission

The Kernel is a small, provider-neutral causal contract implemented by the
supported execution hosts. The distribution also ships one conservative,
process-local reference interpreter. That interpreter currently converts an
untrusted terminal model response into either a complete ordered Tool-result
fact set or one admitted authoritative final answer.

It is not an Agent platform, session host, policy engine, workflow engine, plugin runtime, or product executor.

The contract defines what must remain true. `AgentLoopRunner`, its
sequential loop, Tool batching, queue policy, state phases, executors, and
validation algorithms define how the current reference interpreter makes it
true. Those mechanisms are not themselves part of the contract.

## Contract invariants

Every supported interpreter MUST preserve:

1. terminal `ModelResponse` authority: provisional stream observations are not
   authoritative model facts;
2. closed, fail-closed model terminal status;
3. stable message and external-operation occurrence identity, with no lost or
   orphaned pending, settled, or unknown facts;
4. exact advertised-contract/executed-binding consistency across the whole
   authoritative operation lifetime;
5. contract validation before authoritative Tool dispatch and before successful
   output or final admission;
6. fail-closed rejection of incomplete, truncated, malformed, or ambiguous
   authoritative calls;
7. a distinction between operations that may change externally meaningful
   state and operations that do not intentionally do so;
8. possible-dispatch classification, conservative `UNKNOWN` outcomes, and no
   hidden replay of uncertainty;
9. deadline, cancellation, Host hard bounds, occurrence issue/settlement,
   process-local control acceptance, and final authority linearization;
10. one exact pre-dispatch Tool-admission boundary, one final-admission boundary, and one authoritative final result;
11. bounded passive observation that cannot change execution truth.

The current synchronous Tool API projects invariant 3 as a complete ordered
ToolCall/ToolResult batch before the next Provider turn. That remains mandatory
for `AgentLoopRunner`, current Session materialization, and current Durable
lowering. The deeper law is explicit occurrence lifecycle without lost facts;
a future asynchronous interpreter would need an explicit `PENDING` algebra and
new conformance evidence rather than weakening the current transcript in place.

`READ_ONLY` means only “no intentional externally meaningful mutation.” It does not mean pure, deterministic, idempotent, free, concurrency-safe, or replayable.

The current `READ_ONLY | WRITE` enum is the minimal 0.1 representation of the
mutation distinction; the number of Java enum values is not itself a timeless
causal law.

## Contract and certified mechanisms

The current reference interpreter deliberately uses one sequential Provider
loop, complete-batch preflight and settlement, fixed steering/follow-up
boundaries, bounded semaphores, a replay publisher, JSON Schema validation, and
`AgentLoopState.Phase`. These are supported implementation/compatibility
choices, not requirements for every future interpreter.

Terminal authority does not permanently forbid speculative computation. A
future interpreter may speculate only when the work is non-authoritative,
discardable, separately bounded and authorized, and cannot create an externally
meaningful mutation before terminal confirmation. The current reference
interpreter performs no speculation.

An alternative parallel, asynchronous, speculative, or event-driven
interpreter MUST first pass independent property/differential tests, malformed
input cases, boundary fault injection, cancellation/deadline/control races,
UNKNOWN/no-replay checks, identity/lifecycle checks, and crash matrices wherever
durability is claimed. Only then may Product evidence compare task quality,
latency, token/cost, or resource use. No generic Interpreter SPI is selected.

## Normative non-goals

The Kernel MUST NOT own or name:

- Session persistence, history materialization, compaction, memory, or RAG;
- Context discovery or security-classification taxonomies;
- Skills, MCP, A2A, remote agents, sandbox, workspace, browser, terminal, or LSP;
- risk, policy, approval, attestation, manifest, or guardrail frameworks;
- idempotency, retry, reconcile, compensation, or crash recovery;
- Provider discovery, credentials, routing, or fallback;
- graph/planner/task-manager, background jobs, or distributed ownership;
- a plugin, middleware, DI, service-registry, profile, bundle, or scope-tree runtime.

Optional-layer vocabulary MUST NOT appear in Kernel public termination enums, event-code ownership, or value objects. Domain-specific detail belongs in the owning module's bounded reason code or result.

## Extension rule

A concept may enter the Kernel only when all answers are YES:

1. Universal: nearly every correct Agent runtime needs it.
2. Causal: omitting it breaks execution truth or safety.
3. Unliftable: a Harness, host, adapter, or decorator cannot enforce it at the same exact boundary.
4. Stable: its meaning is likely to remain stable for five years.

The only currently admitted external seams are two narrow gates with different
decision algebras:

1. a Tool-admission gate after exact binding, schema/closure validation, and
   Kernel limit reservation, but before intent commit and before any executable
   handler dispatch; it returns `ACCEPT` or `REJECT`;
2. a finalization gate for a final model candidate after local candidate/schema validation, but before final commit; it returns `ACCEPT`, `CONTINUE`, or `REJECT`. A tool that explicitly completes a Run follows the separate tool-result admission path.

`CONTINUE` does not rewrite the candidate. The runtime atomically commits that
candidate with bounded runtime-owned feedback and starts a newly materialized
Step under the existing Run limits.

In a Durable host, freeze the validated candidate before invoking a gate. The current implementation persists the observation under the original Effect identity before applying its decision. Recovery reads the retained result or reconciles the original observation; it does not invoke the gate again. If neither exists, the outcome remains unknown. The gate object itself is never persisted. A timeout, failure or cancellation cannot fabricate a decision. Reduction performs no new external I/O. See [Durable conformance](../reference/DURABLE_CONFORMANCE.md).

Each position accepts at most one Host-composed gate. Neither gate can rewrite
facts, invoke a Tool, replace a binding, or become a middleware chain. Their
contracts contain no policy, approval, risk, guardrail, or Extension
vocabulary. A null, unclassified gate exception or gate timeout fails closed as a Host boundary failure; an accepted cancellation retains its cancellation semantics. Neither permits dispatch or final adoption.

## Failure law

After a model or WRITE-tool boundary may have started, an untyped exception, timeout, cancellation, or ambiguous terminal signal MUST become an unknown outcome unless the adapter proves a known failure. The Kernel MUST NOT hide that uncertainty with retry.

Stable causal facts MUST be represented by typed fields and closed enums. A
reserved metadata key cannot own Tool-result outcome/disposition/error,
terminal Run failure, or control-settlement state. Open metadata remains an
application/provider extension surface and cannot override those facts.

## Compatibility law

Kernel API is Compatibility Ring 0 and carries the highest stability bar. Causal semantics live under `core.causal`; reference execution mechanisms live under `core.interpreter`. Cross-artifact visibility does not imply application support: boundaries are reviewed explicitly in `scripts/unsupported-public-api-prefixes.txt`, never inferred from package naming.

That same declaration may identify a supported value by its exact binary type name and an internal collaboration member by its exact owner and full reviewed generic declaration. Such an exception does not promote sibling types, enclosing types or the containing package. A changed or missing declaration requires another boundary review; `@hidden` alone does not remove an entry from the public API gate. The public API baseline continues to check the remaining supported surface.

Production `AgentMessage` uses ordered `MessageContent`; `ToolResult` uses the
narrower `ToolResultPayload`. Their current Java shapes do not by themselves
establish Public 1.0 freeze. Content changes MUST preserve role, order, identity,
Tool correlation, limits and causal closure without hidden resource I/O or
Provider-specific types. These requirements apply to the production types, codecs,
digests and provider adapters.

The causal contract and root authority are not targets of the ordinary
automated optimization lane. A candidate cannot change causal truth, UNKNOWN
handling, admission positions, evaluator authority, or promotion rules and
certify itself under those changed rules. Certified interpreter mechanisms may
evolve under an independent contract oracle. Contract semantics may
still evolve when a concrete external-model, crash, race, or protocol
counterexample proves an invariant incomplete. Any such change must update the
contract and corresponding regression tests. Task-score improvement alone does
not establish correctness.
