# Longo 文档导航

[English](README.md) | 简体中文

选择与你的任务对应的文档。所有维护中的文档均提供英文和简体中文版本；技术契约和示例以当前源码与验证范围为准。

## 快速开始

- [项目介绍与快速开始](../README.zh.md)
- [企业接入指南](reference/ENTERPRISE_ADOPTION.zh.md)
- [能力组合与运行条件](reference/CAPABILITY_COMPOSITION.zh.md)
- [Longo Code 产品与架构](product/LONGO_CODE.zh.md)

## 架构与运行契约

- [架构索引与一致性测试](architecture/README.zh.md)
- [架构与工程原则](architecture/ARCHITECTURE_PRINCIPLES.zh.md)
- [Small Kernel 与 Typed Extension Fabric](architecture/LONGO_ARCHITECTURE.zh.md)
- [Kernel 契约](architecture/KERNEL_CONTRACT.zh.md)
- [Harness 契约](architecture/HARNESS_CONTRACT.zh.md)
- [包与公共 API 布局](architecture/PACKAGE_LAYOUT.zh.md)
- [内核制品体积预算](architecture/KERNEL_FOOTPRINT_BUDGET.zh.md)
- [模型尝试计量](guides/model-attempt-accounting.zh.md)
- [兼容性策略](COMPATIBILITY_POLICY.zh.md)

## 产品与集成

- [Code Agent](reference/CODE_AGENT.zh.md)
- [Product Host](reference/PRODUCT_HOST.zh.md)
- [App Server 协议](reference/APP_SERVER_PROTOCOL.zh.md)
- [Provider 一致性验证](reference/PROVIDER_CONFORMANCE.zh.md)
- [Web Search 与 Evidence](reference/WEB_SEARCH_EVIDENCE.zh.md)
- [MCP 集成](../integrations/longo-mcp/README.zh.md)
- [ACP 产品协议边缘](../product/protocols/longo-acp/README.zh.md)
- [TypeScript 客户端](../product/clients/typescript/README.zh.md)
- [Terminal 客户端](../product/clients/terminal/README.zh.md)
- [Web 客户端](../product/clients/web/README.zh.md)
- [Desktop 客户端](../product/clients/desktop/README.zh.md)

## 持久执行与运维

- [CompileFlow Durable 集成](../integrations/compileflow/longo-durable/README.zh.md)
- [Durable 运维](reference/DURABLE_OPERATIONS.zh.md)
- [Durable 一致性验证](reference/DURABLE_CONFORMANCE.zh.md)
- [执行可靠性](reference/EXECUTION_RELIABILITY.zh.md)
- [PostgreSQL 会话](reference/POSTGRES_SESSION.zh.md)
- [持久审计](reference/PERSISTENT_AUDIT.zh.md)
- [OpenTelemetry](reference/OPENTELEMETRY.zh.md)
- [运维手册](reference/OPERATIONS_RUNBOOK.zh.md)
- [威胁模型](reference/THREAT_MODEL.zh.md)
- [HTTP Session 服务](../services/longo-http/README.zh.md)
- [Java Session 客户端](../services/longo-client/README.zh.md)
- [Managed Service](../services/longo-service/README.zh.md)
- [File Session 存储](../sessions/longo-session-file/README.zh.md)

## 评测与发布

- [评测基线](reference/EVALUATION_BASELINE.zh.md)
- [HarnessBench](reference/HARNESSBENCH.zh.md)
- [对抗性可靠性基准](reference/ADVERSARIAL_RELIABILITY_BENCHMARK.zh.md)
- [性能基线](reference/PERFORMANCE_BASELINE.zh.md)
- [发布标准](reference/RELEASE_CRITERIA.zh.md)
- [发布流程](RELEASING.zh.md)
- [变更日志](../CHANGELOG.zh.md)

## 贡献与支持

- [贡献指南](../CONTRIBUTING.zh.md)
- [支持说明](../SUPPORT.zh.md)
- [安全政策](../SECURITY.zh.md)
- [文档与双语维护](LOCALIZATION.zh.md)

## 维护约定

架构规范定义职责和语义边界；模块契约定义具体行为、输入、输出、限制与失败语义；发布标准规定资格门禁。各语言版本应与源码和彼此保持一致。

修改文档后运行：

```bash
python3 scripts/verify-documentation.py
python3 scripts/verify-documentation-localization.py
```
