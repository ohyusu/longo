# Longo 0.1 release criteria and evidence matrix

English | [简体中文](RELEASE_CRITERIA.zh.md)

This page lists candidate acceptance criteria for Longo `0.1.0-alpha.1` (Developer Preview). See release notes for the publication status of each capability.

## 1. The 0.1 commitment

The 0.1 release focuses on an embeddable Java Agent framework and runtime.

1. Core defines the model → tool → model execution rules; Durable must preserve those rules in its own interpreter.
2. Validate tool calls, arguments, effects, deadlines, cancellation and final results before taking the corresponding execution decision. Preserve unknown outcomes.
3. Harness fixes the model, context and executable tools for each step.
4. `HarnessExtension` assembles explicitly supplied capabilities without a dynamic plugin runtime.
5. Core remains independent of session storage, governance, skills, provider SDKs, products and external protocols.
6. Durable remains a developer preview until it meets the requirements in section 4.

The public content boundary uses four narrow algebras: ordered message content, resource descriptor, Tool-result payload and JSON/free-form Tool input. Before freezing the API, verify them along actual production types, codecs, digests and heterogeneous Provider adapters rather than substituting parallel proof-only models.

MCP, A2A, Marketplace, dynamic JVM package loader, IDE/UI, Multi-Agent and general workflow DSL are not completion criteria for the 0.1 Kernel. Such capabilities belong at independent typed/protocol edges with separately declared maturity.

## 2. Status and evidence rules

| Status | Meaning |
|---|---|
| PROVEN | Current candidate, scope, environment, command and raw results are recorded and sufficient to support the specific claim |
| IMPLEMENTED | Code exists, but real-environment, fault or long-term evidence required for the claim is missing |
| PREVIEW | Available for evaluation; API, operational or compatibility boundaries are not stable |
| EXTERNAL | Qualification depends on real credentials, systems, platforms or design partners |
| MISSING | Implementation or required contract does not exist |

Maintain a separate result table for each candidate, bound to source commit/tree, artifact digest, toolchain, date and environment. Record passed, failed, skipped and unexecuted items. Skips are not passes; subset reruns must not be double-counted with their parent suites. Retain original records of failures, fixes, continuation and targeted reruns, and explain final coverage. Fields without evidence remain unverified; requirements on this page do not imply results.

## 3. Candidate qualification matrix

| Scope | Contracts to verify | Independent qualification and limits |
|---|---|---|
| SDK build | Clean verification of JDK 17+ default reactor, docs, public API and actual release assembly | Release bytes use the JDK pinned in the release process; Desktop source entry and Managed product graph additionally require JDK 21+ and paired dependencies |
| Tiny Kernel | Exact ToolCall, schema, terminal status, UNKNOWN, cancellation/deadline, complete transcript and final admission | New Runners pass the same conformance; cannot interpret the same fact with weaker semantics |
| Adversarial reliability | Exact oracle/test selectors and manifest honesty in `evals/reliability/scenarios-v1.json` | Real large JVM repository repair and Durable recovery after lost external WRITE response require independent verification |
| Coding / Cost / Causal / Chaos | `evals/baseline-v1.json` and `evals/evaluation_baseline.py` bind exact argv, digest, duration and revision | Live models, billing, counterbalanced cache, external transactions, multi-platform OCI and long soak are promoted separately by Lane |
| Harness Step composition | Provider/Contributor/Admission, limits, duplicate/failure handling, immutable snapshot and digest | A new seam declares composition semantics first and verifies schema/binding drift |
| Content algebra | InMemory/File/PostgreSQL-column/Durable codecs, request digest, heterogeneous Provider projection and negative matrix | Each modality proves authority, bounds, exact identity, persistence and at least two heterogeneous adapters; a `Reference` locator does not invent a remote byte digest |
| Harness Extension Delivery | Standalone non-reactor artifact consumption, typed seams, Host provenance, same internal/external path, conflicts before Model, failure atomicity and full SHA-256 provider identity | Manifest grants no trust/permission; explicitly supplied `AutoCloseable` providers remain borrowed; generation switching and retention are separately verified |
| ACP edge | initialize/new/prompt/update/cancel/close, concurrent start/close and real stdio peer | Independent profile; keep Kernel/Harness free of ACP dependencies; real IDE integration requires separate evidence |
| MCP edge | Bounded catalog, current authorization, first-write cancellation, next-Step drift, zero blind retries after possible dispatch and cleanup for current Local READ adapter | Verify with the fixture-pinned official peer; do not claim support for Managed WRITE, full MCP, Resources/Prompts authority or durable MRTR from this |
| Generic Plugin Runtime | No current Service Registry, dynamic DI/unload or general plugin operating system | Revisit only when real requirements prove typed/static solutions insufficient |
| Local Governance | Typed Tool/final/Step admission, Approval/Policy and canonical Step attestation | Independent security review and durable audit/attestation operations evidence; no second Runtime truth |
| Context provenance | Non-authority boundary of `MessageRole.CONTEXT`; Provider identity enters Provider view, not Session permission | All adapters use the same provenance contract |
| App Server approval | requested/auto-approved/resolved two-stage receipt; release Tool only after authoritative resolved is physically written; disconnect fails closed | Multi-process/network Host separately verifies reconnect, dedupe and authority |
| File Session | File force, atomic move, `session.commit-uncertain` on directory force failure, crash/filesystem/upgrade/capacity | Atomic visibility of Windows default provider is not power-loss durability of directory entries; use verified backend for power-loss promises |
| PostgreSQL Session | Concurrency, commit UNKNOWN, restart, HA/PITR and soak of current schema | Codec/unit passes do not replace real database gate |
| Provider adapters | Recorded corpus, dependency-removal, indexed stream, opaque continuation, stable Tool ID/usage, no hidden SDK retries when claiming single physical attempts | Verify native/Spring live differential, protocol upgrades, rate limiting/disconnect and load separately; promote new native adapters on fidelity evidence |
| Longo Code | Product layering, protocol, workspace ownership and failure boundaries | Separate evidence for live models, real tasks, isolated execution, platform signing, installation upgrade/rollback and soak |
| Command containment | `UNCONFINED` runs must not claim complete descendant cleanup; root exit or empty observation list does not prove no late writes | Verify OCI/OS confinement when a closed command boundary is needed; report boundary, backendCleanupVerified and cleanupProven separately for each execution |
| Public API | Generate full ledger from actual candidate JARs and review each difference | Manifest defines current release scope; internal same-version Protocol/codec and tests attachments do not become stable SDK API |
| CompileFlow Process bridge | Optional profile at pinned paired revision, actual business Process/Agent composition and upgrade | Isolated from Kernel and uses CompileFlow artifacts paired with current candidate |
| Process-native Durable | Stable topology, same-path rematerialization, portable evidence, exact drift rejection, occurrence-frozen recovery, approval Wait and finalization Effect/reduce | Complete current profile first, then pass all Section 4 promotion gates |
| Supply chain / release | Complete source archive, bilingual documentation, current API, candidate repository consumers, source/Javadoc, license/SBOM, checksum, signing and provenance | Expand exact set from `scripts/release-modules.txt` and `scripts/release-artifact-variants.json`; currently 19 Java artifacts, parent/BOM and attachments total 80 Maven payload identities; verify each artifact's contents |

Release consumers must separately cover all-modules compilation of actual staged artifacts, the execution loop with direct API/Core dependencies (Core brings in Protocol transitively), File plain/BOM, Protocol/HTTP BOM consumption and allowed internal tests attachments. Local SNAPSHOT smoke does not establish formal release-consumer qualification. The signed ZIP's set, bytes, checksums and signatures must match the actual manifest; unsigned digests of the two release jobs must agree. Central upload can only be an explicit USER_MANAGED stage; final public release requires separate authorization. See [Releasing](../RELEASING.md) for commands and evidence retention boundaries.

### Runtime state and event interpretation

- `AgentEventCodes.MODEL_RESPONSE_OBSERVED` means the model boundary received a structurally valid response. `TOOL_SUCCEEDED` means a tool returned a successful result that passed local output validation. Read Session commit state from the Session journal.
- `AgentRunState.RUNNING` is nonterminal. When handling accepted input, `settleRun` uses the original Run's termination fact. `reconcileStoppedRun` requires confirmation that the original Run stopped, then checks the journal against the original messages.
- `ModelAttemptStore.observeCall(runId, callId)` reads recorded physical attempts at one observation point. Distinguish unsupported observation, successful empty read and existing usage records.

## 4. Durable promotion gates

Each candidate must verify these contracts on the actual production path:

- Exact Process Version/source is Durable Kernel identity.
- Provider and Tool are ordinary `execution="effect"` Actions.
- The binding determines the original `manual/retry/reconcile` recovery plan before the Effect is issued. The default manual binding may reconcile an existing receipt, not repeat external work.
- CompileFlow records the original Effect identity; Longo does not maintain a competing execution registry.
- Preserve the engine Effect ID across attempts of that operation. Business deduplication across Runs requires an independently defined business key.
- Invalid tool calls or arguments cannot dispatch the executable tool handler.
- Static deployment/binding pins complete Agent contract, native application deployment artifact digest, full Model/Tool universe and policy digest. Runtime Generation is diagnostic only, not recovery identity.
- Each model step prepares, materializes and admits its exact snapshot before provider dispatch. Tool admission and approval are separate routes after the model response.
- Committed `DurableStepEvidence` persists exact model/options/conversation/visible Tool binding and Step digest.
- Dynamic Context/Tool subset/Model/options evolve only within static universe.
- Retain the validated final candidate and the decision from the finalization Effect. Deterministic reduction applies ACCEPT/CONTINUE/REJECT; recovery reconciles the retained decision instead of re-invoking an uncertain gate. The gate object itself is not persisted.
- Exact-call `REQUIRE_APPROVAL` enters CompileFlow Wait after policy Effect commit. No Tool Effect before approval; deterministic recovery after one-shot WaitToken completion.
- Runtime/model/tool/binding mismatch fails closed on recovery.

All of these must be completed before promotion to Supported:

1. Product token protection mapping for exact-call approval Wait, Outbox delivery, stale/tamper and crash/reconnect evidence.
2. PostgreSQL commit-before/after-response, lease, retry and reconcile crash matrix for current Process-native path.
3. Actual external business transaction verification for normal/reconciled/unknown Tools.
4. Deployment and retirement contracts for historical deployment, Runtime Generation, Process Version, action bean and artifact.
5. At least one independent design partner system plus 24h/7d soak.

## 5. Release materials

Archive at least the following for each candidate:

- Clean build and raw per-module surefire/failsafe reports.
- Current public API ledger and diff.
- Source/Javadoc/DocLint, dependency convergence and license/SBOM.
- Candidate JAR/POM/checksum/signature/provenance.
- Same-version fault evidence for every claimed Provider/Session/Durable capability.
- Proven, unproven, rollback and known limitations inventory.

Use dedicated, rotatable credentials for live tests.

## 6. Release sequence

1. Stabilize Kernel/Harness/Extension contracts; freeze the Public 1.0 API ledger only after the Content Algebra proof gate.
2. Complete clean verification of default and optional profiles.
3. Promote Provider, Session, Product and Durable independently without borrowing one another's evidence.
4. Complete supply-chain, upgrade/rollback and security drills.
5. Publish the corresponding stable tag only when every product commitment in the matrix is PROVEN.

See the [architecture document](../architecture/LONGO_ARCHITECTURE.md) and [Durable conformance](DURABLE_CONFORMANCE.md) for Durable semantics.
