# Longo Architecture & Engineering Principles

English | [简体中文](ARCHITECTURE_PRINCIPLES.zh.md)

> Status: Normative\
> Scope: architecture ownership, semantic admission, implementation and release decisions

## 1. One current truth

This document defines ownership and engineering constraints across the runtime.
The Kernel and Harness contracts specify domain-specific requirements.
Release claims require verification of the candidate artifacts.

No document grants an execution, authority or release guarantee by itself.

## 2. Owner before abstraction

Before introducing a concept, identify the fact it represents, its single
semantic owner, the exact causal boundary where it matters, and the layer that
can enforce it. Shared spelling, repeated plumbing, future usefulness, or
framework parity do not establish ownership.

The normative topology is:

```text
Product -> Harness -> Causal Kernel

Governance   orthogonal authorization owner
Durable      optional generic durable causal machine
Capability   typed implementation plane
```

- Agent Core owns causal state, deterministic reduction, occurrence truth,
  exact binding, terminal authority and external uncertainty.
- Harness owns typed dynamic composition, Session continuity and exact Step
  materialization.
- Governance owns policy, approval, attestation and manifests.
- CompileFlow Durable owns generic crash recovery, leases, retry/reconcile and
  durable occurrence machinery.
- Product/Host owns profiles, credentials, sandboxing, workspace, UI and
  application resources.

## 3. Kernel admission test

A new Kernel concept is admitted only when every answer is YES:

1. **Universal** — nearly every correct Agent runtime needs it.
2. **Causal** — omitting it breaks execution truth or safety.
3. **Unliftable** — Harness, Host, adapter or decorator cannot enforce it at
   the same exact boundary.
4. **Stable** — its meaning is likely to remain stable for five years.

Failure of any condition keeps the concept outside Kernel. Preview status is
not permission to freeze speculative generic surfaces.

## 4. Causal laws

- Terminal `ModelResponse` is authoritative; stream fragments are provisional.
- Tool intent is committed before executable dispatch.
- Once Model or WRITE work may have reached external I/O, timeout,
  cancellation, ambiguous transport failure or lost response is `UNKNOWN`
  unless the adapter proves a known failure.
- `UNKNOWN` is never hidden by automatic replay.
- Provider-visible declaration and executed binding stay exact for the whole
  occurrence.
- `EffectKind` states only intentional external mutation: `READ_ONLY` or
  `WRITE`. It does not imply purity, idempotency, retry safety, policy, approval
  or recovery.
- Session preserves conversation causality; it is not durable external-effect
  recovery truth.
- Fixed causal facts use typed fields and closed enums, never reserved metadata
  keys. Tool-result identity/outcome/disposition/error and terminal Run failure
  are typed; `AgentResult` has no open metadata authority surface.

## 5. Composition laws

**Dynamic before Step; exact after Step.** Discovery, selection and projection
may be dynamic before materialization. A `HarnessStepSnapshot` freezes exact
provider, options, conversation, Tool bindings, problems, generation evidence
and digest for the causal Step. No ambient lookup may silently replace that
truth afterward.

**Freeze evidence, not ambient privilege.** Durable recovery pins the exact
historical binding and occurrence recovery evidence. It does not infer retry
safety from names, `READ_ONLY`, metadata, current Host state or a newer runtime
generation.

Harness extension seams remain concrete and typed. There is no generic
middleware onion, `PluginContext`, service registry, authority registry or
arbitrary Tool rewrite path.

**Annotations are not authority.** `Agent.metadata` is a bounded application
annotation map, excluded from the canonical Agent contract digest and unable to
grant execution authority. Tool declarations expose no open metadata map: no
current Provider adapter has an end-to-end semantic projection for one. Future
Provider-specific features require typed capabilities/options and canonical
request evidence. Workspace-root identity belongs to the Product/application
execution binding, not to Agent annotations.

**Durable finalization saves the original observation before reduction.** Freeze the validated final candidate before calling the external `FinalizationGate`. Save its decision under the original Effect identity, then apply `ACCEPT`, `CONTINUE` or `REJECT` without new external I/O. `CONTINUE` commits the candidate and runtime-owned feedback before the next Step. Receipt-only reconciliation can recover a retained result or observation without invoking the gate again; missing evidence remains unknown. A timeout or failure cannot fabricate a decision.

## 6. Engineering law

Reason deeply; implement the simplest complete design. Prefer one owner, one
truth and one path. Reuse an existing exact boundary before adding a type.
Large cohesive classes are hotspots to inspect, not violations to split by LOC.

Every architecture or API change ends with a separate subtraction pass:

- delete concepts without a current stable consumer;
- delete duplicate paths and catch/rethrow plumbing;
- remove compatibility shims before the first supported freeze;
- reject speculative maps, registries, factories and universal value models;
- retain complexity only where executable causal or product evidence requires
  it.

Performance changes require measurements. Durable promotion requires crash,
lease, response-loss, reconcile, historical-binding and retention evidence;
more primitives are not a substitute.

Closed versioned records reject unknown fields, fractional integers, overflow,
and coercion at their own compatibility ring. Open application/provider
metadata stays open; this rule does not create a universal parser framework.
Carrier `toString()` output exposes identities, counts, and presence only; it
must not reveal prompt, Tool argument/result, structured output, or metadata
values. Cross-language open event payloads are protected by Java-issued golden
fixtures consumed by the real client parser, not by a monolithic event union.

## 7. Freeze and release gates

- Architecture may freeze when ownership and topology are closed.
- Core semantics freeze only after causal inconsistencies and UNKNOWN races are
  executable-proof complete.
- Public API freezes only after subtraction and a regenerated same-revision API
  baseline.
- Durable remains Preview until its fault matrix is executable against the
  claimed storage/runtime boundary.
- Release Ready requires a complete Maven Wrapper, clean deterministic source
  archive, no AppleDouble/build/dependency/secret residue, and test evidence,
  SBOM and artifact digests bound to the same source revision.

Feature count, document labels, version numbers and architecture-review prose
cannot promote a gate. Evidence can.
