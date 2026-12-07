# Longo 架构索引

[English](README.md) | 简体中文

## 架构与契约

- [架构与工程原则](ARCHITECTURE_PRINCIPLES.zh.md)
- [详细架构设计](LONGO_ARCHITECTURE.zh.md)
- [内核契约](KERNEL_CONTRACT.zh.md)
- [Harness 契约](HARNESS_CONTRACT.zh.md)
- [能力组合与事实边界](../reference/CAPABILITY_COMPOSITION.zh.md)
- [Longo Code 产品与架构](../product/LONGO_CODE.zh.md)

Longo 定义 Agent、会话与轮次如何运行，CompileFlow 提供通用持久执行及恢复。宿主和客户端通过公开契约接入，不重新定义执行规则。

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

## 运行时分层与实现阶段

运行时分为 Product → Harness → Kernel 三层。集成模块实现具体能力，治理负责策略，Durable 负责持久执行。为了理解应用如何装配和运行，可以再区分三个阶段；它们不是额外的运行时层。

1. 定义：声明 Agent、模型与工具契约、效果、预算以及类型明确的扩展能力。
2. 装配：解析配置，为当前运行时绑定能力；Harness 在每个步骤开始前固定所选配置。
3. 执行：直接执行、通过 Harness 执行、启用治理，或通过 CompileFlow Durable 执行。

定义不依赖某个 Runner 的内部实现。Runner 可以增加保障，但不能改变 Agent 或工具的基本语义。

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
