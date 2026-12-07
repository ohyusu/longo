# Longo 架构索引

[English](README.md) | 简体中文

## 架构与契约

- [Architecture & Engineering Principles](ARCHITECTURE_PRINCIPLES.zh.md)
- [Small Kernel 与 Typed Extension Fabric](LONGO_ARCHITECTURE.zh.md)
- [Kernel Contract](KERNEL_CONTRACT.zh.md)
- [Harness Contract](HARNESS_CONTRACT.zh.md)
- [能力组合与事实边界](../reference/CAPABILITY_COMPOSITION.zh.md)
- [Longo Code 产品与架构](../product/LONGO_CODE.zh.md)

CF 拥有通用持久执行语义；Longo 拥有 Agent、Session、Turn 与 Harness 的领域语义。Host 与产品通过明确的契约接入，不反向改写内核语义。

## 工程与运维契约

- [兼容性策略](../COMPATIBILITY_POLICY.zh.md)
- [发布标准](../reference/RELEASE_CRITERIA.zh.md)
- [Code Agent](../reference/CODE_AGENT.zh.md)
- [HarnessBench](../reference/HARNESSBENCH.zh.md)
- [对抗性可靠性基准](../reference/ADVERSARIAL_RELIABILITY_BENCHMARK.zh.md)
- [App Server 协议](../reference/APP_SERVER_PROTOCOL.zh.md)
- [产品 Host](../reference/PRODUCT_HOST.zh.md)
- [Durable 一致性验证](../reference/DURABLE_CONFORMANCE.zh.md)
- [性能基线](../reference/PERFORMANCE_BASELINE.zh.md)
- [威胁模型](../reference/THREAT_MODEL.zh.md)
- [Web Search / Evidence](../reference/WEB_SEARCH_EVIDENCE.zh.md)
- [运维手册](../reference/OPERATIONS_RUNBOOK.zh.md)
- [发布流程](../RELEASING.zh.md)

## 三层语义主干与三个工程平面

规范语义主干是 Product → Harness → Causal Kernel；Capability 是实现平面，Governance/Durable
是正交语义所有者。以下 Definition/Composition/Execution 只是从制品与执行阶段观察系统的工程视图，
不是再增加三个 Runtime 层：

1. Definition Plane：Agent、Model contract、Tool contract、Effect、Budget、typed capability contract 与 Extension descriptor；
2. Composition Plane：Harness concrete typed seams、resolved Profile、Runtime Generation 与 immutable Step snapshot；
3. Execution Plane：direct、Harness、Governed 和 CompileFlow Durable host。

Definition 不引用某个 Runner 的内部类型。Runner 可以增加保障，但不能重新解释 Agent/Tool 的基本语义。

## 依赖规则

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

- API JDK-only；
- Core 不依赖 Spring、Provider 实现、DB、外部协议 SDK 或 CompileFlow；当前复用第一方 `protocol` 的严格 JSON 读取与纯值编解码。`protocol` 的生产依赖为 API 与 Jackson Core，连接管理、RPC request ledger、产品 Session 生命周期仍由外层拥有；
- 原生 OpenAI Responses 与 Spring AI 都只适配 model boundary，不执行工具；Spring 只是可选生态桥接层；
- Code 是公共 Runtime 上的产品模块；文件工具强制 workspace 边界，command 的 OS sandbox 仍由宿主拥有；
- App Server 只投影 Code/Runtime 权威事实；协议 lifecycle、request ledger 和 wire DTO 不进入 Core；
- Terminal 只维护 bounded disposable view；renderer、React 和 process supervisor 不进入 Java Runtime；
- Product Host 内置 DeepSeek。其他提供方通过 `ServiceLoader` 加载。Desktop 的 `desktop-product-providers` profile 将 OpenAI 和智谱（Zhipu）加入运行时，Anthropic 由独立的 Spring AI 扩展包提供。
- Session Store 不控制 Effect truth；
- Governance 在 dispatch 前形成 attestation；
- MCP/A2A/ACP/OTel 保持 versioned edge；ACP 是 Product interop，不与 A2A delegation 合并；OTel adapter 只派生公开 event，不进入 Core；
- 当前 CompileFlow bridge 只依赖 ProcessEngine 等 public API，且不进入默认 Reactor；
- 当前 Durable preview 生产模块与外部 conformance 只依赖公开 CompileFlow API；
- Durable 内核不得依赖 Agent。

## 一致性测试位置

- Runtime：[AgentLoopRunnerConformanceTest.java](../../testing/longo-testkit/src/test/java/io/github/ohyusu/longo/testkit/AgentLoopRunnerConformanceTest.java)
- Code：[CodeWorkspaceTest.java](../../product/longo-code/src/test/java/io/github/ohyusu/longo/code/workspace/CodeWorkspaceTest.java) 与 [CodeWorkspaceRuntimeTest.java](../../product/longo-code/src/test/java/io/github/ohyusu/longo/code/workspace/CodeWorkspaceRuntimeTest.java)
- App Server：[LongoAppServerTest.java](../../product/longo-app-server/src/test/java/io/github/ohyusu/longo/appserver/LongoAppServerTest.java) 与 [AppProtocolContractTest.java](../../product/longo-app-server/src/test/java/io/github/ohyusu/longo/appserver/protocol/AppProtocolContractTest.java)
- Governance：[GovernanceContractTest.java](../../longo-governance/src/test/java/io/github/ohyusu/longo/governance/manifest/GovernanceContractTest.java)
- Provider：[OpenAiResponsesModelTest.java](../../models/longo-openai/src/test/java/io/github/ohyusu/longo/openai/OpenAiResponsesModelTest.java) 与 [SpringAiModelTest.java](../../models/longo-spring-ai/src/test/java/io/github/ohyusu/longo/springai/SpringAiModelTest.java)
- Session：[FileSessionStoreTest.java](../../sessions/longo-session-file/src/test/java/io/github/ohyusu/longo/session/file/FileSessionStoreTest.java)
- Product Session：[ProductSessionStoreTest.java](../../product/longo-product-host/src/test/java/io/github/ohyusu/longo/producthost/session/ProductSessionStoreTest.java)
- ACP Product edge：[LongoAcpAgentInteropTest.java](../../product/protocols/longo-acp/src/test/java/io/github/ohyusu/longo/acp/LongoAcpAgentInteropTest.java)
- 产品提供方扩展包的工厂测试：[OpenAiProductProviderFactoryTest.java](../../product/provider-packs/longo-product-provider-openai/src/test/java/io/github/ohyusu/longo/product/provider/openai/OpenAiProductProviderFactoryTest.java)、[ZhipuProductProviderFactoryTest.java](../../product/provider-packs/longo-product-provider-zhipu/src/test/java/io/github/ohyusu/longo/product/provider/zhipu/ZhipuProductProviderFactoryTest.java)、[AnthropicProductProviderFactoryTest.java](../../product/provider-packs/longo-product-provider-anthropic/src/test/java/io/github/ohyusu/longo/product/provider/anthropic/AnthropicProductProviderFactoryTest.java)
- PostgreSQL Session：[PostgresSessionStoreIT.java](../../sessions/longo-session-postgres/src/test/java/io/github/ohyusu/longo/session/postgres/PostgresSessionStoreIT.java)
- OpenTelemetry：[OpenTelemetryAgentObserverTest.java](../../integrations/longo-opentelemetry/src/test/java/io/github/ohyusu/longo/opentelemetry/OpenTelemetryAgentObserverTest.java)
- Loop-runner load/resource：[AgentLoopRunnerSoakTest.java](../../testing/longo-soak-tests/src/test/java/io/github/ohyusu/longo/soak/AgentLoopRunnerSoakTest.java)
- Skills：[SkillLoaderTest.java](../../longo-skills/src/test/java/io/github/ohyusu/longo/skill/SkillLoaderTest.java)
- CompileFlow：[CompileFlowIntegrationTest.java](../../integrations/compileflow/longo-process/src/test/java/io/github/ohyusu/longo/process/CompileFlowIntegrationTest.java)
- Durable Process/identity：[DurableAgentProcessTest.java](../../integrations/compileflow/longo-durable/src/test/java/io/github/ohyusu/longo/durable/runtime/DurableAgentProcessTest.java)
- Durable portable state：[DurableAgentStateCodecTest.java](../../integrations/compileflow/longo-durable/src/test/java/io/github/ohyusu/longo/durable/protocol/DurableAgentStateCodecTest.java)
- Durable occurrence plan：CompileFlow `TbbpmDurableEffectActionCompilerTest.java`

各 Runner 运行同一套 Runtime 一致性测试。Durable Runner 还需覆盖崩溃窗口的故障注入测试。
