# Longo Java package layout

English | [简体中文](PACKAGE_LAYOUT.zh.md)

## Design rules

Java packages express semantic ownership, dependency direction and visibility boundaries. Do not split directories mechanically by file count or retain giant flat packages solely because of existing `package-private` dependencies.

1. Root packages contain only a module's principal facade, composition root or indivisible core state machine.
2. Subpackages own clear domain vocabulary, state or lifecycle; do not create one package per class for symmetry.
3. Cross-package collaboration uses meaningful domain public types and minimal operations; local helper state remains `private` or visible only within its owner package.
4. Align test packages with the semantic owner under test; place cross-domain scenarios at the composition root.
5. Generic packages such as `internal`, `impl`, `util`, `utils`, `support`, `misc` and `spi` are prohibited.
6. Packages do not replace module boundaries. Cross-release units and optional dependencies are still represented by Maven modules.

Java subpackages are independent packages at the language level; default visibility does not automatically extend across them. Accordingly, the project explicitly designs collaboration contracts instead of relying on directory appearance for "hierarchical visibility."

## Current semantic partitioning

| Module | Package | Ownership |
|---|---|---|
| API | `api.*` | Caller contracts for Agent, Model, Tool, Runtime, identity, message and admission |
| API wire implementation | `api.wire` | Canonical writer, wire scalars and format validation; public Ref stays in original semantic API package. First-party encoding implementation is not stable user API; only precisely supported Actor and CanonicalMaterial values are exceptions. No copied writer or reverse Protocol dependency |
| Protocol | `protocol.json` / `protocol.decode` / `protocol.runtime` / `protocol.management` | Bounded syntax readers and version-selected codecs for runtime observations, limits and management values; same-version collaboration, not stable user API; no execution or admission authority |
| HTTP | `http` | HTTP server adapter, authentication and observation for common Session Protocol; Local fixed loopback; Managed borrows existing authority and explicitly configures listen address |
| Client | `client` | Bounded remote Session consumption based on API, Protocol and JDK HTTP; server retains execution and authorization authority |
| Core | `core.causal` | Causal facts shared by all interpreters |
| Core | `core.model` | Model invocation, attempt budget and model input/output handling |
| Core | `core.diagnostics` | Fixed bounded transition capture and pure value projection; no scanning files/JARs/JDKs and no ownership of file export or replay execution |
| Diagnostics | `diagnostics` | Optional Host adapter for explicit runtime measurement, private file export and offline pure reducer replay; no execution or authorization authority |
| Core | `core.interpreter` | Integrated local reference interpreter state machine; boundary calls, control inbox, step materialization and causal commit jointly maintain linearization of one run |
| Harness | `harness` | Harness configuration and runtime composition root |
| Harness | `harness.step` | Immutable Step, admission, provider identity, diagnostics and materialization |
| Harness | `harness.context` / `model` / `tool` | Three extensible contributions: Context, Model and Tool |
| Harness | `harness.session` | Session journal, paging and Session-bound execution |
| Harness | `harness.session.input` | Retained steering/follow-up input and mutation |
| Durable | `durable` | Deployment, installation and external service facade |
| Durable | `durable.protocol` | Persisted frame, state codec, outcome and exact step evidence |
| Durable | `durable.runtime` | CompileFlow action bridge and live run coordination |
| Durable | `durable.binding` | Model/Tool binding and canonical identity |
| Durable | `durable.effect` | Effect attempt, execution and reconciliation |
| Durable | `durable.material` | Immutable publication materials, business operation identity, binding description and material closure; no execution or authorization |
| Durable | `durable.admission` / `session` | Command admission, authoritative Session reads and binding |
| Durable | `durable.postgres` / `jdbc` | PostgreSQL persistence and connection transaction boundary |
| Durable | `durable.business` / `child` / `context` | Business operations, child sessions and context work |
| Durable | `durable.evidence` / `progress` / `model` / `extension` | Evidence retention, progress, model facts and CompileFlow extensions |
| Governance | `governance.manifest` | Application manifest, contract digest and verification |
| Governance | `governance.attestation` | Runtime attestation, audit persistence and step admission |
| Governance | `governance.policy` / `approval` | Tool policy and exact-call approval |
| Web Search | `websearch` | Provider-neutral search/page adapter contract and failure certainty |
| Web Search | `websearch.evidence` | Run-scoped source truth, digest, citation and bounded retention |
| Web Search | `websearch.tool` | `web_search` / `web_open` / `web_find` Harness Tool projection |
| MCP Client | `mcp` | MCP integration used by independent applications through Harness ToolProvider; located in `integrations/longo-mcp` |
| ACP | `acp` | Product protocol adapter for external editors and clients; located in `product/protocols/longo-acp` |
| DeepSeek Web Search adapter | `websearch.deepseek` | DeepSeek Anthropic-compatible wire, explicit credentials, single-dispatch mapping and usage provenance |
| App Server | `appserver` | External server facade and launch entry point |
| App Server | `appserver.protocol` | Wire value, schema, JSON codec and bounded transport |
| App Server | `appserver.runtime` | Per-run projection, approval brokerage and lifecycle coordination |
| App Server | `appserver.task` / `session` / `store` | Product Host contracts (including retained Run and workspace capability interfaces), Session data contracts and storage interfaces |
| Code | `code` | `CodeAgent`, `CodeAgentRun` and `CodeAgentService` product facades |
| Code | `code.workspace` | Workspace ownership, safe paths, mutation, artifacts and change evidence |
| Code | `code.execution` | Execution backend, capability profile, command settlement and fault boundary |
| Code | `code.context` | Repository instructions and environment snapshot |
| Code | `code.evidence` | Host-facing outcome, artifact page, recovery, diff and canonical evidence encoding |
| Product Host | `producthost` | Sole composition entry point of first-party `CodeProductHost` and per-run orchestration |
| Product Host | `producthost.session` | Catalog, lineage, run lease, title and retained input |
| Product Host | `producthost.context` | Prompt resolution, skill, recovery context and projection |
| Product Host | `producthost.workspace` | Canonical workspace identity, reference and preview |
| Product Host | `producthost.evidence` | Artifact ingress, run evidence, review reference and delivery recovery |
| Product Host | `producthost.delivery` | Git handoff, workspace revert and delivery routing |
| Product Host | `producthost.state` | UI state and project approval grant |
| Product Host | `producthost.statefile` | Owner-private file permissions and atomic publication |
| Product Host | `producthost.terminal` | Session-bound interactive terminal lifecycle |
| Product Host | `producthost.configuration` / `provider` | Host configuration, execution profile and provider-pack contract |
| Product Host | `producthost.governance` | Product capability authorization policy |
| Service | `service` / `service.operations` | Managed Service composition entry point and operations |
| Service | `service.application` / `service.application.release` / `service.application.storage` | Application publication, runtime artifacts and deployment file I/O |
| Session stores | `session.codec` / `file` / `postgres` | Session format and file/database implementations |
| Model adapters | `openai` / `deepseek` / `springai` | Independent model provider adapters |
| Integration | `process` / `opentelemetry` | CompileFlow process bridge and OpenTelemetry observation adapter |
| Extensions | `extension` / `skill` | Harness extension assembly and Skill loading/validation |
| Testkit / CLI | `testkit` / `cli` | Test capabilities and developer command-line entry |

`core.interpreter`, `harness.session` and `appserver.session` contain relatively many files, but respectively represent a single state machine, a single Session journal domain and a pure wire DTO family. None mixes a second owner. Further splitting would scatter the same invariants across packages, so retain these semantic aggregates rather than treating them as flat-package exemptions.

## Maven directory rules

- Every leaf module uses standard Maven `src/main/java`, `src/main/resources`, `src/test/java` and `src/test/resources`.
- Leaf directory name matches `artifactId`.
- `extensions`, `models`, `sessions`, `integrations`, `product`, `testing` and similar paths are repository category directories only, not meaningless Maven aggregators.
- Root `pom.xml` explicitly aggregates leaf modules. Optional ecosystem capabilities are activated by profiles. Public `longo-bom` is independent of the development parent POM and aligns only actually published Java artifact versions.
- Keep the runtime, integrations, products and their conformance tests in one repository so related contract changes can be reviewed together.
- Currently 19 Java artifacts are planned for publication. Protocol/Session codec are same-version internal collaboration artifacts; HTTP is a Ring 2 preview adapter, Client is a remote Session consumer, and Diagnostics is an optional Host adapter. Harness/quickstart examples are source-only and not deployed as Maven artifacts. See `scripts/release-modules.txt` for the exact inventory.

API canonical wire is owned by API's `api.wire` package, with support level controlled by the exact unsupported ledger. Source, tests and release artifacts jointly undergo repository-wide boundary checks. Do not introduce exceptions to the generic internal-package prohibition or move/copy the writer into Protocol.

## Documentation and client directories

- `docs/reference` retains current-version reference contracts, API inventory and operational guides; future release versions do not name directories.
- `product/clients/typescript` is the first-party App Protocol client SDK. Terminal, Web and Desktop consume package exports, not cross-directory SDK implementation or generated protocol sources.
- Clients keep their own lockfiles and independent build snapshots; snapshots and caches do not enter source artifacts.

## Automated gates

`scripts/verify-repository-boundaries.sh` automatically rejects:

- empty directories and generic/`internal` packages;
- Java package and physical path mismatch;
- split packages across Maven modules;
- previously migrated types returning to old packages;
- leaf directory and `artifactId` mismatch;
- category directories becoming meaningless aggregators;
- Product dependencies entering Framework in reverse, or API/Core depending on upper layers.

The gate does not impose a maximum number of classes per package. New subpackages must identify owner, state, invariants and callers. Merging packages must also demonstrate shared lifecycle and invariants.
