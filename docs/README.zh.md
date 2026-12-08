# Longo 文档

[English](README.md) | 简体中文

这里按使用场景组织文档。初次接触 Longo，请先运行不需要模型密钥的示例；再根据需要选择 Local 或 Managed。所有维护中的页面均提供英文和简体中文版本。

## 快速开始

- [运行第一个示例](../README.zh.md#快速开始)
- [在独立 Java 应用中接入第一个真实模型](guides/FIRST_MODEL.zh.md)
- [嵌入 Agent，完成两轮会话](../examples/longo-example-harness/README.zh.md)
- [开发自己的 Local 或 Managed 应用](../examples/managed-application-standalone/README.zh.md)
- [选择运行时能力与依赖](reference/CAPABILITY_COMPOSITION.zh.md)

## 应用开发

- [在当前权限下调用业务服务](../examples/enterprise-read-standalone/README.zh.md)
- **接入文件或 PostgreSQL 会话存储**：[文件 SessionStore](../sessions/longo-session-file/README.zh.md) · [PostgreSQL Session 运行契约](reference/POSTGRES_SESSION.zh.md)
- **通过 Direct 或 HTTP 使用 Local 会话**：[独立 Local Session 消费者](../examples/local-session-standalone/README.zh.md) · [Longo Client](../services/longo-client/README.zh.md) · [Longo HTTP](../services/longo-http/README.zh.md)
- **接入 MCP 工具**：[MCP：独立 Local Session 消费者](../examples/mcp-standalone/README.zh.md) · [MCP Client / Local READ](../integrations/longo-mcp/README.zh.md)
- **通过 ACP 接入外部客户端**：[独立 Local ACP 应用](../examples/acp-standalone/README.zh.md) · [共同 Session 上的 ACP v1 接入层](../product/protocols/longo-acp/README.zh.md)
- [为会话选择技能](../examples/skills-standalone/README.zh.md)
- **使用记忆、检索与上下文摘要**：[独立应用中的显式 Local Memory](../examples/memory-standalone/README.zh.md) · [独立应用中的显式工具文本预览](../examples/context-preview-standalone/README.zh.md) · [Local Context 应用](../examples/context-operation-standalone/README.zh.md)
- [委托子会话处理任务](../examples/child-session-standalone/README.zh.md)
- [从历史轮次创建会话分支](../examples/session-fork-standalone/README.zh.md)
- [记录模型调用次数和费用](guides/model-attempt-accounting.zh.md)
- [诊断运行问题并重放已记录的决策](../examples/diagnostics-standalone/README.zh.md)
- [接入网页搜索与证据](reference/WEB_SEARCH_EVIDENCE.zh.md)

## 持久执行、部署与恢复

- [企业接入指南](reference/ENTERPRISE_ADOPTION.zh.md)
- [构建配套的 CompileFlow 依赖](../integrations/compileflow/README.zh.md)
- [CompileFlow Durable：构建与装配](../integrations/compileflow/longo-durable/README.zh.md)
- [同库原子受理与会话投影](../integrations/compileflow/longo-durable/SAME_POSTGRESQL_PROFILE.zh.md)
- **部署 Managed 服务**：[Longo Service](../services/longo-service/README.zh.md) · [Managed 产品安装（PREVIEW）](../packaging/managed/README.zh.md) · [Managed reference package](../examples/longo-example-managed/README.zh.md)
- **审批并发布业务变更**：[Managed 业务 WRITE 消费者](../examples/campaign-publish-consumer/MANAGED.zh.md) · [独立活动发布消费者](../examples/campaign-publish-consumer/README.zh.md)
- **核验结果未知的业务操作**：[原业务结果核验：接入与操作指南](reference/DURABLE_OPERATIONS.zh.md) · [业务操作如何安全恢复](../integrations/compileflow/longo-durable/BUSINESS_RECOVERY.zh.md)
- **等待异步业务操作完成**：[原生异步业务操作的独立消费例证](../examples/durable-async-operation-standalone/README.zh.md) · [异步业务操作与 Durable 工具](../integrations/compileflow/longo-durable/ASYNC_BUSINESS_OPERATIONS.zh.md)
- **展示模型生成进度**：[Durable 模型进度的独立消费示例](../examples/durable-model-progress-standalone/README.zh.md) · [Durable 模型进度预览](../integrations/compileflow/longo-durable/TRANSIENT_MODEL_PROGRESS.zh.md)
- **Managed 子会话、上下文与记忆**：[Managed Child：公开作者入口与 HTTP 消费者](../examples/managed-child-standalone/README.zh.md) · [Managed Context 独立消费者](../examples/managed-context-standalone/README.zh.md) · [独立受控 Host](../examples/managed-context-standalone/host/README.zh.md) · [Managed explicit Memory public consumer](../examples/managed-memory-standalone/README.zh.md)
- **Managed 摘要与会话分支**：[Managed Summary 独立应用](../examples/managed-summary-standalone/README.zh.md) · [Managed Summary Host 与受控 peer](../examples/managed-summary-standalone/host/README.zh.md) · [Managed Branch：真实 Child 历史上的公开分支消费者](../examples/session-fork-standalone/managed/README.zh.md)
- [PostgreSQL 恢复演练](../integrations/compileflow/longo-durable/POSTGRES_RECOVERY_DRILL.zh.md)

## 使用或扩展 Longo Code

- [产品介绍](product/LONGO_CODE.zh.md)
- **桌面端**：[Longo Code Desktop](../product/clients/desktop/README.zh.md) · [Desktop 打包边界](../product/clients/desktop/packaging/README.zh.md)
- [终端](../product/clients/terminal/README.zh.md)
- [Web 界面](../product/clients/web/README.zh.md)
- **Java 产品宿主与编码工具**：[第一方 Coding 产品宿主与开发者分发](reference/PRODUCT_HOST.zh.md) · [本地编码工具与执行](reference/CODE_AGENT.zh.md)
- **App Server、协议及 TypeScript 客户端**：[Longo App Server](../product/longo-app-server/README.zh.md) · [Longo App Server Alpha 协议契约](reference/APP_SERVER_PROTOCOL.zh.md) · [Longo App Protocol TypeScript 客户端](../product/clients/typescript/README.zh.md)
- [接入 Managed App Server](../examples/managed-appserver-standalone/README.zh.md)

## 架构与技术参考

- [架构索引](architecture/README.zh.md)
- **架构原则与详细设计**：[Longo 架构与工程原则](architecture/ARCHITECTURE_PRINCIPLES.zh.md) · [Longo 架构](architecture/LONGO_ARCHITECTURE.zh.md)
- **内核与 Harness 契约**：[Longo Kernel 契约](architecture/KERNEL_CONTRACT.zh.md) · [Longo Harness 契约](architecture/HARNESS_CONTRACT.zh.md)
- **包结构与依赖体积**：[Longo Java package 布局](architecture/PACKAGE_LAYOUT.zh.md) · [内核制品体积预算](architecture/KERNEL_FOOTPRINT_BUDGET.zh.md)
- **公共 API 兼容性及协议读取**：[Longo 兼容性策略](COMPATIBILITY_POLICY.zh.md) · [Longo Protocol](../longo-protocol/README.zh.md)
- [模型提供方一致性测试](reference/PROVIDER_CONFORMANCE.zh.md)
- **执行可靠性与持久执行验证**：[执行可靠性与恢复契约](reference/EXECUTION_RELIABILITY.zh.md) · [Longo Durable 实现与证据](reference/DURABLE_CONFORMANCE.zh.md)

## 运维与故障处理

- [运维与应急手册](reference/OPERATIONS_RUNBOOK.zh.md)
- **可观测性与持久审计**：[OpenTelemetry 观察层运行契约](reference/OPENTELEMETRY.zh.md) · [持久审计运行契约](reference/PERSISTENT_AUDIT.zh.md)
- **安全政策与威胁模型**：[安全政策](../SECURITY.zh.md) · [Longo Threat Model](reference/THREAT_MODEL.zh.md)
- [报告缺陷与寻求帮助](../SUPPORT.zh.md)

## 测试与评测

- **评测基线与性能测试**：[Coding + Cost + Causal + Chaos Evaluation Baseline](reference/EVALUATION_BASELINE.zh.md) · [Local Runtime 性能与资源基线](reference/PERFORMANCE_BASELINE.zh.md)
- **编码任务评测 HarnessBench**：[Longo Code HarnessBench v1 契约](reference/HARNESSBENCH.zh.md) · [Longo Code HarnessBench](../evals/code/README.zh.md)
- [可靠性与故障注入评测](reference/ADVERSARIAL_RELIABILITY_BENCHMARK.zh.md)
- [评测中的模型请求计量](../evals/code/provider-meter-host-src/README.zh.md)
- **Managed 服务与 CI 作业验证示例**：[Managed Service 外部消费验收](../testing/conformance/longo-durable-conformance/MANAGED_SERVICE.zh.md) · [CI 作业工具：复用原 Effect 等待最终结果](../testing/conformance/longo-durable-conformance/CI_JOB_EXAMPLE.zh.md)
- [Managed 二进制切换验证](../scripts/managed-binary-consumer-src/README.zh.md)

## 贡献与发布

- [贡献指南](../CONTRIBUTING.zh.md)
- [文档与双语维护](LOCALIZATION.zh.md)
- **发布标准与发布流程**：[Longo 0.1 发布标准与证据矩阵](reference/RELEASE_CRITERIA.zh.md) · [发布 Longo](RELEASING.zh.md)
- [变更日志](../CHANGELOG.zh.md)

## 维护约定

修改文档时在同一次变更中更新两种语言，并运行检查：

```bash
python3 scripts/verify-documentation.py
python3 scripts/verify-documentation-localization.py
```
