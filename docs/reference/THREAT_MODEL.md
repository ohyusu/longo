# Longo Threat Model

English | [简体中文](THREAT_MODEL.zh.md)

This document describes the security risks of the developer preview, how Longo addresses them, and what applications and deployments must still verify. For component responsibilities, see the [architecture guide](../architecture/README.md). Test the controls on the actual version and deployment before relying on them.

## 1. Method, scope and hard limits

This model combines risk modeling, data classification and dependency/provenance requirements of [NIST SSDF 1.1](https://csrc.nist.gov/projects/ssdf) with the categories of goal hijack, tool misuse, excessive agency, memory poisoning and cascading failure from [OWASP Top 10 for Agentic Applications 2026](https://genai.owasp.org/resource/owasp-top-10-for-agentic-applications-for-2026/).

Scope includes current API, Local Runtime, governance, Skills, Spring AI, Session, OTel, CLI and the security seams of CompileFlow Process/Durable adapters. Provider services, business Tool handlers, databases/filesystems, Collector, identity systems and application assembly are external systems, but the boundaries they cross must be explicit in this model.

Three hard limits:

1. Model output, remote Context, Skill and MCP declarations and any future remote delegation declarations are never local authorization.
2. A dispatched Provider/WRITE that cannot be proven uncommitted must never be automatically retried as failure.
3. Runtime is not a sandbox. Schema/policy/approval must not be claimed as JVM/OS isolation.

## 2. Assets and data classification

| Asset | Classification | Properties to protect |
|---|---|---|
| Provider/API/database credentials | Secret | Never enter message/event/trace/session/audit; least privilege and rotation |
| system/user/context/model content | Confidential; may contain personal/business data | Minimal retention, explicit projection, excluded from OTel/audit by default |
| Tool arguments/results and request metadata | Confidential; WRITE also integrity-sensitive | Schema, authorization, exact-call approval, no event-based leakage bypass |
| Agent/Tool/Step/Governance definitions | Integrity-critical | Immutable snapshot, digest and version binding |
| Run/Turn/Message/ToolCall and Governance grant/approval ID | Operational | Uniqueness, correct scope, replay resistance; protect as correlatable data |
| Session transcript | Confidential + integrity-critical | Role/identity/closure validation, atomic commit, tenant isolation |
| Durable Effect/Outbox/Trigger truth | Safety-critical | Commit/UNKNOWN semantics, authentication, encryption, deadlines and deduplication |
| Attestation/SBOM/provenance | Integrity-critical | Append/hash chain, signatures/digests, verifiable origin |
| Raw Agent event/log | Confidential when carrying content | Authorize subscribers; filter content before export or persistence; apply retention and access controls |
| Redacted trace/metric/audit | Operational; indirectly sensitive | Allowlist, low cardinality, access/retention policy, tamper resistance |

File Session and File Attestor do not provide encryption at rest. Deployments requiring encryption at rest must provide it through controlled filesystem, disk or external secret/data service; without such controls do not store highly sensitive production data.

## 3. Trust boundaries

```mermaid
flowchart LR
    U["Untrusted user / remote context"] --> R["Agent Runtime"]
    P["Untrusted Provider output"] --> R
    R --> V["Schema + transcript validation"]
    V --> G["Exact Tool admission gate"]
    G --> T["Host Tool handler"]
    R <--> S["Session Store"]
    R --> A["Attestation / domain events"]
    A --> O["OTel / audit consumers"]
    R <--> D["CompileFlow Durable boundary"]
    T --> X["External side-effect system"]
```

- **Untrusted → Runtime**: all text, Provider responses, stream fragments, Session files/rows, Skill packages and Trigger payloads require boundary validation. Java type alone is not proof of trust.
- **Runtime → Tool**: dispatch only after a complete authoritative ToolCall passes entire-batch closure, schema, budget and single Host-composed exact Tool admission gate. Governance/Product may own policy/approval behind the gate, but these concepts do not enter Kernel Tool contract.
- **Runtime → external Effect**: canceling a future is not external cancellation. Truth follows business idempotency key/reconciliation and Durable journal together.
- **Runtime → observation**: event is domain fact; OTel is minimized projection; attestation is version evidence. They cannot substitute for one another.
- **Library → application**: application owns Provider/Tool, executor, DataSource, OTel SDK, credentials, network and OS permissions, and corresponding least-privilege/isolation responsibilities.

## 4. Threat register

IMPLEMENTED means implemented controls and verification entry points exist, not that current candidate has passed. PARTIAL means control still depends on host or real environment. EXTERNAL requires deployment verification. Bind test conclusions to actual version, environment and execution records, not this register or historical probe results.

| ID | Threat and attack path | Current control and verification scope | Status/residual risk |
|---|---|---|---|
| TM-01 | Direct/indirect prompt injection changes goal or induces unauthorized actions | Model does not own authorization; exact Tool binding/schema and Host Tool admission independent of model execution; Context enters Step as bounded typed projection | PARTIAL: cannot filter all injection; deployments minimize Tool capability |
| TM-02 | Goal/tool hijack and excessive agency cause high-impact actions | Runtime-owned loop; `EffectKind.READ_ONLY/WRITE`; complete batch preflight; WRITE serial by default; Governance/Product owns authorization at exact dispatch gate | IMPLEMENTED (Local causal semantics); actual business permission EXTERNAL |
| TM-03 | Truncation, duplicate fields, argument smuggling bypass Tool contract | Offline Draft 2020-12; strict JSON parser; duplicate/trailing/remote-ref rejected; truncated ToolCall not executed | IMPLEMENTED: schema/parser/fuzz/conformance |
| TM-04 | Blind retry after Provider/WRITE timeout duplicates charge/write | `MODEL_OUTCOME_UNKNOWN`/`TOOL_OUTCOME_UNKNOWN`; Local stops; Durable exact Effect + reconcile | IMPLEMENTED (semantics/PG artifact); real-system reconciliation EXTERNAL |
| TM-05 | Forged/replayed approval/grant or substituted approved arguments | Governance/Product binds authorization to exact ToolCall, actor, scope and expiry, checked at sole Tool gate. Approval across restart must lower to general Durable Wait/Trigger, not Kernel or Tool primitive | PARTIAL: Durable approval/Trigger, deployment identity source and key rotation still require real fault/replay evidence |
| TM-06 | Cross-tenant Session read, identity collision or transcript poisoning | namespace + SessionId; role/MessageId/ToolCallId/closure validation; atomic optimistic append; initial schema named uniqueness constraint; corruption fails closed | IMPLEMENTED (PG concurrency, fault and recovery checks); database RBAC/TLS, backup/KMS, managed HA/PITR and cross-region RPO/RTO EXTERNAL |
| TM-07 | Malicious Provider stream/event/Skill/Session exhausts heap, threads or queues | Payload/nesting/token/character/event/session/skill hard caps; run/subscriber/tool-task admission; no unbounded retry; Local load/resource gate | IMPLEMENTED (Local synthetic); PG/Durable/Collector 24h/7d curves EXTERNAL |
| TM-08 | Tool handler reads host files, network or credentials and escapes | Tool handlers receive restricted invocation data, but arbitrary Java code retains process permissions. Before reserving new task state, the built-in Product Host checks the configured OCI executable or required local sandbox launcher. This is not an isolation or cleanup proof. The local command sandbox restricts writes and network access, not all readable host files | EXTERNAL/high: high-risk Tool must use isolated process/container, short-lived credentials and network allowlist |
| TM-09 | Sensitive prompt/argument/result leaks through event, trace or audit | Persistable Tool lifecycle events omit raw args/results. Raw Agent events may include generated text (`model.delta`), argument fragments (`model.tool-call-delta`) and adapter attributes (`model.provider-event`). Authorize subscribers and treat these events as sensitive; a custom subscriber or CLI event log is not a redacted export. File Attestor stores digest/bounded metadata only; OTel strict allowlist drops delta/provider attrs | IMPLEMENTED (lifecycle events and local SDK; scan final Collector egress with injected probes); interactive subscriber authorization and custom adapter/backend retention EXTERNAL |
| TM-10 | Malicious Skill/adapter or supply-chain dependency replaces execution logic | Extension provenance, Skill digest, Manifest/Run/Turn snapshot; pinned Actions, SBOM/license policy, SHA256, OIDC attestation workflow, CodeQL/OSV | IMPLEMENTED; first real tag/provenance and independent review EXTERNAL |
| TM-11 | Cancellation/deadline race continues Provider/Tool/Session work after terminal | Active-boundary cancellation, late delta rejection, safe turn boundary, runner close ownership, race tests | IMPLEMENTED (cooperative); synchronous blocking third-party code cannot safely be forcibly killed |
| TM-12 | Parallel Tool race, reordered WRITE or half-batch transcript | WRITE serialized; bounded READ_ONLY work gains no replay/idempotency promise; assistant intent independently committed before dispatch; ToolResult commits individually in call order; reopen closes unresolved items first without automatic replay | IMPLEMENTED (Local causal boundary; not atomic cross-execution commit of intent and complete batch) |
| TM-13 | SQL/file-path injection, corrupt record, dangerous schema or disconnect at commit boundary | Parameterized JDBC, no namespace SQL interpolation, fixed migration location, strict JSON, normal row locks, repeatable-read, published migration freeze policy, UNKNOWN reload resolution | IMPLEMENTED (PG/File and faults on both sides of commit); first postrelease real schema upgrade, DB proxy/failover differences remain matrix work |
| TM-14 | Telemetry cardinality/cost attack or observation mistaken for truth | Metric has limited outcome only; fixed span/event names; IDs only in trace; schema v2/sequence/terminal fail closed | IMPLEMENTED (local SDK; Collector protocol boundary requires independent verification); backend/soak EXTERNAL |
| TM-15 | Build/release workflow replaced by third-party action or artifact | Actions pinned by full SHA; Dependabot updates; pinned JDK/tool versions; source/Javadoc/legal/SBOM/checksum verifier | IMPLEMENTED; repository branch protection/tag attestation EXTERNAL |
| TM-16 | Misconfiguration treats Local/File/Preview as production exactly-once/security boundary | README, SECURITY, release matrix and module contracts explicitly state non-guarantees; UNKNOWN not downgraded to success | PARTIAL: deployment review and drills still required |
| TM-17 | Audit file replaced, original inode truncated/appended, disk exhausted or crash leaves partial record | Exclusive lock, path identity, committed byte length, hash chain, synchronous force, poison; ENOSPC, process halt and cross-filesystem recovery checks | IMPLEMENTED (single writer/local process); malicious admin, hardware power loss, remote immutable archive/signing and soak EXTERNAL |
| TM-18 | Dispatched Coding command reader/timeout/child failure misreported as ordinary failure; patch recovery overwrites external modification; container client exits leaving workload | The command record distinguishes failures before and after dispatch. Local OS sandboxing restricts writes and network access; it cannot establish durable cleanup. OCI binds image digest, platform and resource limits, keeps cid/env on the host, uses a restricted environment and creation handshake, persists the original container ID before start and verifies exit evidence, non-force removal and exact-ID absence during cleanup. Missing proof means UNKNOWN. Patch recovery uses backups, a journal, hashes and permissions | IMPLEMENTED (host, local sandbox and OCI controls); verify the actual OS sandbox, Podman/Docker engine, Linux rootless/rootful/SELinux, cleanup after a host crash and hostile repositories separately; EXTERNAL/high |
| TM-19 | Coding benchmark executes malicious tests on Host, reads credentials/host files, or fabricates task success with mutable images, residual containers, incomplete reports, tracked drift left by image build, missing/symlinked offline dependencies, tampered Git metadata or altered hidden tests | Task-image preparer accepts task-specific `image@sha256`/linux-amd64 only, checks frozen HEAD, resets and rechecks clean tree on disposable overlay with no host mount, and copies workspace and `/root/.m2/repository` within bounds. Command HOME rejects symlinks; cache digest enters comparison identity, missing fails closed. Digest-bound Maven settings pin release/plugin `updatePolicy=never`, `checksumPolicy=fail`, disable snapshot, `network=none`; OCI v3 pins JVM user home to prevent Maven writing `/testbed`. Product Host maps commands back to `/testbed` and uses artifact/command HOME outside workspace. Trial rechecks `.git` metadata, uses isolated Host Git to extract patch from frozen base and rejects overlap with verifier test paths. Fresh verifier has no network/host mount/Provider credential; test patch precedes candidate patch, bounded Surefire XML requires exact F2P/P2P. No settlement without confirmed deletion of each container | IMPLEMENTED (synthetic control-plane); actual task image, offline cache completeness, multitask setup, cross-platform uid/rootfs/VM, upstream parser/scorer cross-reproduction and malicious repo require independent verification, EXTERNAL/high. Preparation success is not model trial success |
| TM-20 | User drops local file outside Composer; Chromium default navigation takes shared Renderer outside Java-issued App Origin | Before authentication Renderer cancels window-wide default dragover/drop only for `DataTransfer.types=Files`; event still propagates to Product-owned Composer staging. Electron Main independently rejects cross-origin navigation with exact-origin `will-navigate` | IMPLEMENTED (event propagation and text negative controls); actual Chromium Composer/outside drop and packaged lifecycle require independent verification |

TM-19 upstream cross-reproduction must separately cover healthy baseline, resolved candidate and multiple tasks, comparing original test sets and scoring. Research evaluator also has an independent supply-chain licensing boundary: upstream root `LICENSE` and some actually executed files' SPDX identifiers differ. Running source directly requires file-level license review and explicit research-use confirmation before clone/execution. It does not enter default commercial CI or release chain and is not distributed with Longo. Use confirmation does not replace license authorization; see [security policy](../../SECURITY.md).

## 5. Security invariants and verification locations

1. **Unadmitted code cannot reach handler:** `AgentLoopRunnerConformanceTest` covers schema, truncate, exact Tool admission, cancellation and complete-batch failure; Governance/Product tests separately verify policy/approval lowering.
2. **Uncertain outcomes cannot become success:** Local conformance covers UNKNOWN after Provider/WRITE possible dispatch. `DurableAgentProcessTest` and CompileFlow occurrence-plan/Worker tests verify UNKNOWN left to Process Effect recovery, recovery plan frozen with occurrence, shared schema for normal/recovered result. Adapter PostgreSQL response-loss, lease reclamation and cross-Worker reconcile must run against actual graph, database and candidate artifacts; compiler-only evidence is not database crash evidence.
3. **Corrupt Session cannot enter Provider:** API transcript tests, File/PG Session tests cover role, ID, closure, corruption and concurrency.
4. **Sensitive content excluded from built-in telemetry and attestation projections:** `FileStepAttestorTest` and `OpenTelemetryAgentObserverTest` use malicious attributes/content scanning.
5. **Resources cannot grow without bounds:** `ResourceBoundsContractTest`, runtime conformance, parser mutation, store capacity tests and `AgentLoopRunnerSoakTest`. Cross PG/Durable/Collector long-term RSS/heap/queue/disk still need 24h/7d soak.
6. **Release inputs traceable:** `check-release-source.sh`, same-JDK dual-build hash gate, `verify-release-candidate.sh`, `verify-sbom-policy.sh`, CodeQL, OSV, dependency review and tag attestation workflow. Credential-free Central job passes verified commit SHA to protected signing job, which checks out by SHA and revalidates tag, rejecting tag-move TOCTOU during environment approval.
7. **Audit failure cannot bypass dispatch:** `FileStepAttestorTest` covers path/inode/size changes; `run-persistent-audit-conformance.sh` covers process halt, real ENOSPC, partial-tail rejection, cross-filesystem copy/hash/reopen and continuous force on dedicated bounded volume.

Any fix changing Tool/EffectKind/UNKNOWN/Session/event schema must update corresponding contracts, negative tests, compatibility/migration notes and this register together, not only add comments or denylist.

## 6. 1.0 security gates

Before GA retain:

- CodeQL, OSV, dependency/license review, SBOM and provenance results for current tag;
- at least one threat-model walkthrough and findings by someone other than implementation author;
- data flow and least-privilege review of actual Provider/WRITE/Session/Collector deployment;
- six drill categories: prompt injection → unauthorized WRITE, approval replay, response-loss, Session tenant mix-up, telemetry leakage and dependency compromise;
- actual engine flag/uid/mount/network/rootfs/resource/credential/termination conformance for digest-pinned OCI command boundary across claimed Podman/Docker, native Linux/rootless/rootful platforms; complete healthy baseline, resolved-candidate, multitask upstream cross-reproduction and malicious repository drill. Evaluator source execution limited to isolated research environment after independent license review;
- zero unresolved Critical/High; Medium requires owner, deadline and explicit risk acceptance;
- tabletop records for [operations and incident response runbook](OPERATIONS_RUNBOOK.md).

Associate every verification result with candidate version at release, retaining failures, skips and uncovered platforms. Implementation existence, documentation completeness or one controlled trial cannot replace these security gates.
