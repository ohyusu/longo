# Longo architecture index

English | [简体中文](README.zh.md)

## Architecture and contracts

- [Architecture & Engineering Principles](ARCHITECTURE_PRINCIPLES.md)
- [Detailed architecture](LONGO_ARCHITECTURE.md)
- [Kernel Contract](KERNEL_CONTRACT.md)
- [Harness Contract](HARNESS_CONTRACT.md)
- [Capability composition and factual boundaries](../reference/CAPABILITY_COMPOSITION.md)
- [Longo Code: product and architecture](../product/LONGO_CODE.md)

Longo defines how agents, sessions and turns work. CompileFlow supplies general durable execution and recovery. Hosts and clients use the public contracts without redefining the execution rules.

## Engineering and operations contracts

- [Compatibility policy](../COMPATIBILITY_POLICY.md)
- [Release criteria](../reference/RELEASE_CRITERIA.md)
- [Code Agent](../reference/CODE_AGENT.md)
- [HarnessBench](../reference/HARNESSBENCH.md)
- [Adversarial reliability benchmark](../reference/ADVERSARIAL_RELIABILITY_BENCHMARK.md)
- [App Server protocol](../reference/APP_SERVER_PROTOCOL.md)
- [Product Host](../reference/PRODUCT_HOST.md)
- [Durable conformance](../reference/DURABLE_CONFORMANCE.md)
- [Performance baseline](../reference/PERFORMANCE_BASELINE.md)
- [Threat model](../reference/THREAT_MODEL.md)
- [Web Search / Evidence](../reference/WEB_SEARCH_EVIDENCE.md)
- [Operations runbook](../reference/OPERATIONS_RUNBOOK.md)
- [Releasing](../RELEASING.md)

## Runtime layers and implementation stages

The conceptual runtime has three layers: Product → Harness → Kernel. Integrations implement capabilities, governance handles policy, and Durable handles persistent execution. To understand how an application is assembled and run, distinguish the following three stages; these are not extra runtime layers.

1. Definition: declare the agent, model and tool contracts, effects, budgets and typed extension capabilities.
2. Composition: resolve the profile and bind the capabilities for a runtime generation; Harness freezes the selected configuration for each step.
3. Execution: run directly, through Harness, with governance, or through CompileFlow Durable.

Definitions do not depend on the implementation of a particular Runner. A Runner can add guarantees but cannot change the basic semantics of an agent or tool.

## Dependency rules

```text
A -> B means A depends on B (selected direct dependencies)

longo-protocol   -> longo-api
longo-core       -> longo-api, longo-protocol
longo-harness    -> longo-api, longo-core, longo-protocol
longo-governance -> longo-api, longo-harness

longo-code       -> longo-api, longo-core, longo-harness
longo-app-server -> longo-api, longo-harness, longo-code, longo-governance
longo-product-host -> longo-app-server and selected runtime/integration modules
longo-web        -> longo-app-server, longo-governance, longo-product-host

Model adapters   -> longo-api
longo-durable    -> longo-api, longo-protocol, longo-core, longo-harness
                    + public CompileFlow Durable API
longo-process    -> longo-api + public CompileFlow Process API
longo-acp        -> longo-api + ACP SDK
longo-mcp        -> longo-api, longo-protocol, longo-harness
longo-opentelemetry -> longo-api + OpenTelemetry API
```

- API is JDK-only.
- Core does not depend on Spring, Provider implementations, databases, external protocol SDKs or CompileFlow. It currently reuses first-party `protocol` strict JSON reading and pure value encoding/decoding. The production dependencies of `protocol` are API and Jackson Core; connection management, RPC request ledger and product Session lifecycle remain owned by outer layers.
- Native OpenAI Responses and Spring AI adapt only the model boundary and do not execute tools; Spring is an optional ecosystem bridge.
- Code is a product module built on the public Runtime. File tools enforce the workspace boundary; the host still owns the OS sandbox for commands.
- App Server projects authoritative Code/Runtime facts only. Protocol lifecycle, request ledger and wire DTOs do not enter Core.
- Terminal maintains only a bounded disposable view. Renderer, React and process supervision do not enter the Java Runtime.
- Product Host includes DeepSeek. Other providers are loaded through `ServiceLoader`. Desktop's `desktop-product-providers` profile adds OpenAI and Zhipu to the runtime; Anthropic is supplied by a separate Spring AI extension pack.
- A Session Store preserves conversation history; it does not establish whether an external Effect actually occurred.
- Configured Governance gates can record attestation before dispatch; they are not a substitute for the host's authorization or isolation.
- MCP, ACP and OpenTelemetry are optional integrations. ACP connects external clients; it is not an A2A delegation implementation. No first-party A2A adapter is shipped. The OpenTelemetry adapter observes public events without entering Core.
- The current CompileFlow bridge uses public CompileFlow APIs such as ProcessEngine and is not part of the default reactor.
- Production modules and external conformance in the current Durable preview depend only on public CompileFlow APIs.
- CompileFlow’s generic Durable kernel must not depend on Longo’s Agent model.

## Conformance test locations

- Runtime: [AgentLoopRunnerConformanceTest.java](../../testing/longo-testkit/src/test/java/io/github/ohyusu/longo/testkit/AgentLoopRunnerConformanceTest.java)
- Code: [CodeWorkspaceTest.java](../../product/longo-code/src/test/java/io/github/ohyusu/longo/code/workspace/CodeWorkspaceTest.java) and [CodeWorkspaceRuntimeTest.java](../../product/longo-code/src/test/java/io/github/ohyusu/longo/code/workspace/CodeWorkspaceRuntimeTest.java)
- App Server: [LongoAppServerTest.java](../../product/longo-app-server/src/test/java/io/github/ohyusu/longo/appserver/LongoAppServerTest.java) and [AppProtocolContractTest.java](../../product/longo-app-server/src/test/java/io/github/ohyusu/longo/appserver/protocol/AppProtocolContractTest.java)
- Governance: [GovernanceContractTest.java](../../longo-governance/src/test/java/io/github/ohyusu/longo/governance/manifest/GovernanceContractTest.java)
- Provider: [OpenAiResponsesModelTest.java](../../models/longo-openai/src/test/java/io/github/ohyusu/longo/openai/OpenAiResponsesModelTest.java) and [SpringAiModelTest.java](../../models/longo-spring-ai/src/test/java/io/github/ohyusu/longo/springai/SpringAiModelTest.java)
- Session: [FileSessionStoreTest.java](../../sessions/longo-session-file/src/test/java/io/github/ohyusu/longo/session/file/FileSessionStoreTest.java)
- Product Session: [ProductSessionStoreTest.java](../../product/longo-product-host/src/test/java/io/github/ohyusu/longo/producthost/session/ProductSessionStoreTest.java)
- ACP Product edge: [LongoAcpAgentInteropTest.java](../../product/protocols/longo-acp/src/test/java/io/github/ohyusu/longo/acp/LongoAcpAgentInteropTest.java)
- Product provider pack factory tests: [OpenAiProductProviderFactoryTest.java](../../product/provider-packs/longo-product-provider-openai/src/test/java/io/github/ohyusu/longo/product/provider/openai/OpenAiProductProviderFactoryTest.java), [ZhipuProductProviderFactoryTest.java](../../product/provider-packs/longo-product-provider-zhipu/src/test/java/io/github/ohyusu/longo/product/provider/zhipu/ZhipuProductProviderFactoryTest.java), and [AnthropicProductProviderFactoryTest.java](../../product/provider-packs/longo-product-provider-anthropic/src/test/java/io/github/ohyusu/longo/product/provider/anthropic/AnthropicProductProviderFactoryTest.java)
- PostgreSQL Session: [PostgresSessionStoreIT.java](../../sessions/longo-session-postgres/src/test/java/io/github/ohyusu/longo/session/postgres/PostgresSessionStoreIT.java)
- OpenTelemetry: [OpenTelemetryAgentObserverTest.java](../../integrations/longo-opentelemetry/src/test/java/io/github/ohyusu/longo/opentelemetry/OpenTelemetryAgentObserverTest.java)
- Loop-runner load/resource: [AgentLoopRunnerSoakTest.java](../../testing/longo-soak-tests/src/test/java/io/github/ohyusu/longo/soak/AgentLoopRunnerSoakTest.java)
- Skills: [SkillLoaderTest.java](../../longo-skills/src/test/java/io/github/ohyusu/longo/skill/SkillLoaderTest.java)
- CompileFlow: [CompileFlowIntegrationTest.java](../../integrations/compileflow/longo-process/src/test/java/io/github/ohyusu/longo/process/CompileFlowIntegrationTest.java)
- Durable Process/identity: [DurableAgentProcessTest.java](../../integrations/compileflow/longo-durable/src/test/java/io/github/ohyusu/longo/durable/runtime/DurableAgentProcessTest.java)
- Durable portable state: [DurableAgentStateCodecTest.java](../../integrations/compileflow/longo-durable/src/test/java/io/github/ohyusu/longo/durable/protocol/DurableAgentStateCodecTest.java)
- Durable occurrence plan: CompileFlow `TbbpmDurableEffectActionCompilerTest.java`

The shared runtime conformance tests define the behavior that each supported Runner must preserve. Durable Runners additionally require fault-injection tests across the claimed crash windows.
