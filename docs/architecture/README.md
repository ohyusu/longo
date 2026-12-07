# Longo architecture index

English | [简体中文](README.zh.md)

## Architecture and contracts

- [Architecture & Engineering Principles](ARCHITECTURE_PRINCIPLES.md)
- [Small Kernel and Typed Extension Fabric](LONGO_ARCHITECTURE.md)
- [Kernel Contract](KERNEL_CONTRACT.md)
- [Harness Contract](HARNESS_CONTRACT.md)
- [Capability composition and factual boundaries](../reference/CAPABILITY_COMPOSITION.md)
- [Longo Code: product and architecture](../product/LONGO_CODE.md)

CF owns general durable execution semantics; Longo owns the domain semantics of Agent, Session, Turn and Harness. Hosts and products integrate through explicit contracts rather than redefining kernel semantics.

## Engineering and operations contracts

- [Compatibility policy](../COMPATIBILITY_POLICY.md)
- [Release criteria](../reference/RELEASE_CRITERIA.md)
- [Code Agent (Chinese)](../reference/CODE_AGENT.zh.md)
- [HarnessBench (Chinese)](../reference/HARNESSBENCH.zh.md)
- [Adversarial reliability benchmark](../reference/ADVERSARIAL_RELIABILITY_BENCHMARK.md)
- [App Server protocol (Chinese)](../reference/APP_SERVER_PROTOCOL.zh.md)
- [Product Host (Chinese)](../reference/PRODUCT_HOST.zh.md)
- [Durable conformance](../reference/DURABLE_CONFORMANCE.md)
- [Performance baseline](../reference/PERFORMANCE_BASELINE.md)
- [Threat model (Chinese)](../reference/THREAT_MODEL.zh.md)
- [Web Search / Evidence](../reference/WEB_SEARCH_EVIDENCE.md)
- [Operations runbook (Chinese)](../reference/OPERATIONS_RUNBOOK.zh.md)
- [Releasing](../RELEASING.md)

## Three semantic layers and three engineering planes

The normative semantic spine is Product → Harness → Causal Kernel. Capability is an implementation plane, and Governance/Durable are orthogonal semantic owners. The Definition, Composition and Execution planes below describe the system from the perspective of artifacts and execution phases; they are not three additional Runtime layers.

1. Definition Plane: Agent, Model contract, Tool contract, Effect, Budget, typed capability contracts and Extension descriptors.
2. Composition Plane: Harness concrete typed seams, resolved Profile, Runtime Generation and immutable Step snapshots.
3. Execution Plane: direct, Harness, Governed and CompileFlow Durable hosts.

Definition does not reference a particular Runner's internal types. A Runner may add guarantees, but must not reinterpret the fundamental Agent/Tool semantics.

## Dependency rules

```text
api ← core ← governance
 ↑
 └──── reference coding product → code (API + bounded JSON only)
        ↑
        └──── first-party app edge → app-server (strict JSONL, not published)
                                   ↑                         ↑
                                   │                         └──── terminal (TypeScript/OpenTUI, standalone offline candidate)
                                   └──── product host (native DeepSeek composition, not published)
                                                        ↑
                                                        └──── optional provider packs (native OpenAI and Zhipu, Anthropic via Spring AI)
 ↑
 └──── optional durable adapter → CompileFlow Durable public API
 ↑      ↑
 └──── Provider/developer adapters (native-openai, spring-ai, skills, session, cli, testkit)
 └──── observability adapter → OpenTelemetry API
 └──── optional compileflow Process bridge → compileflow-api
 └──── optional ACP product edge → official ACP SDK → Native Agent/Product surface
```

- API is JDK-only.
- Core does not depend on Spring, Provider implementations, databases, external protocol SDKs or CompileFlow. It currently reuses first-party `protocol` strict JSON reading and pure value encoding/decoding. The production dependencies of `protocol` are API and Jackson Core; connection management, RPC request ledger and product Session lifecycle remain owned by outer layers.
- Native OpenAI Responses and Spring AI adapt only the model boundary and do not execute tools; Spring is an optional ecosystem bridge.
- Code is a product module built on the public Runtime. File tools enforce the workspace boundary; the host still owns the OS sandbox for commands.
- App Server projects authoritative Code/Runtime facts only. Protocol lifecycle, request ledger and wire DTOs do not enter Core.
- Terminal maintains only a bounded disposable view. Renderer, React and process supervision do not enter the Java Runtime.
- Product Host includes DeepSeek. Other providers are loaded through `ServiceLoader`. Desktop's `desktop-product-providers` profile adds OpenAI and Zhipu to the runtime; Anthropic is supplied by a separate Spring AI extension pack.
- Session Store does not control Effect truth.
- Governance creates attestation before dispatch.
- MCP/A2A/ACP/OTel remain versioned edges. ACP is product interoperability, not A2A delegation. The OTel adapter derives only public events and does not enter Core.
- The current CompileFlow bridge depends only on public APIs such as ProcessEngine and is not part of the default Reactor.
- Production modules and external conformance in the current Durable preview depend only on public CompileFlow APIs.
- The Durable kernel must not depend on Agent.

## Conformance test locations

- Runtime: [AgentLoopRunnerConformanceTest.java](../../testing/longo-testkit/src/test/java/io/github/ohyusu/longo/testkit/AgentLoopRunnerConformanceTest.java)
- Code: [CodeWorkspaceTest.java](../../product/longo-code/src/test/java/io/github/ohyusu/longo/code/workspace/CodeWorkspaceTest.java) and [CodeWorkspaceRuntimeTest.java](../../product/longo-code/src/test/java/io/github/ohyusu/longo/code/workspace/CodeWorkspaceRuntimeTest.java)
- App Server: [LongoAppServerTest.java](../../product/longo-app-server/src/test/java/io/github/ohyusu/longo/appserver/LongoAppServerTest.java) and [AppProtocolContractTest.java](../../product/longo-app-server/src/test/java/io/github/ohyusu/longo/appserver/protocol/AppProtocolContractTest.java)
- Governance: [GovernanceContractTest.java](../../longo-governance/src/test/java/io/github/ohyusu/longo/governance/manifest/GovernanceContractTest.java)
- Provider: [OpenAiResponsesModelTest.java](../../models/longo-openai/src/test/java/io/github/ohyusu/longo/openai/OpenAiResponsesModelTest.java) and [SpringAiModelTest.java](../../models/longo-spring-ai/src/test/java/io/github/ohyusu/longo/springai/SpringAiModelTest.java)
- Session: [FileSessionStoreTest.java](../../sessions/longo-session-file/src/test/java/io/github/ohyusu/longo/session/file/FileSessionStoreTest.java)
- Product Session: [ProductSessionStoreTest.java](../../product/longo-product-host/src/test/java/io/github/ohyusu/longo/producthost/session/ProductSessionStoreTest.java)
- ACP Product edge: [LongoAcpAgentInteropTest.java](../../product/protocols/longo-acp/src/test/java/io/github/ohyusu/longo/acp/LongoAcpAgentInteropTest.java)
- Product provider pack factory tests: [OpenAiProductProviderFactoryTest.java](../../product/provider-packs/longo-product-provider-openai/src/test/java/io/github/ohyusu/longo/product/provider/openai/OpenAiProductProviderFactoryTest.java)、[ZhipuProductProviderFactoryTest.java](../../product/provider-packs/longo-product-provider-zhipu/src/test/java/io/github/ohyusu/longo/product/provider/zhipu/ZhipuProductProviderFactoryTest.java)、[AnthropicProductProviderFactoryTest.java](../../product/provider-packs/longo-product-provider-anthropic/src/test/java/io/github/ohyusu/longo/product/provider/anthropic/AnthropicProductProviderFactoryTest.java)
- PostgreSQL Session: [PostgresSessionStoreIT.java](../../sessions/longo-session-postgres/src/test/java/io/github/ohyusu/longo/session/postgres/PostgresSessionStoreIT.java)
- OpenTelemetry: [OpenTelemetryAgentObserverTest.java](../../integrations/longo-opentelemetry/src/test/java/io/github/ohyusu/longo/opentelemetry/OpenTelemetryAgentObserverTest.java)
- Loop-runner load/resource: [AgentLoopRunnerSoakTest.java](../../testing/longo-soak-tests/src/test/java/io/github/ohyusu/longo/soak/AgentLoopRunnerSoakTest.java)
- Skills: [SkillLoaderTest.java](../../longo-skills/src/test/java/io/github/ohyusu/longo/skill/SkillLoaderTest.java)
- CompileFlow: [CompileFlowIntegrationTest.java](../../integrations/compileflow/longo-process/src/test/java/io/github/ohyusu/longo/process/CompileFlowIntegrationTest.java)
- Durable Process/identity: [DurableAgentProcessTest.java](../../integrations/compileflow/longo-durable/src/test/java/io/github/ohyusu/longo/durable/runtime/DurableAgentProcessTest.java)
- Durable portable state: [DurableAgentStateCodecTest.java](../../integrations/compileflow/longo-durable/src/test/java/io/github/ohyusu/longo/durable/protocol/DurableAgentStateCodecTest.java)
- Durable occurrence plan: CompileFlow `TbbpmDurableEffectActionCompilerTest.java`

Each Runner runs the same Runtime conformance suite. Durable Runners must additionally cover crash windows with fault-injection tests.
