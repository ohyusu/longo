# 变更日志

[English](CHANGELOG.md) | 简体中文

## 尚未发布

- 启用模型调用记账时，预留一次调用额度后、实际请求模型前，再次检查取消和截止时间。如果运行时在请求发出前停止，`ModelAttemptStore.cancelBeforeDispatch` 记录零用量；并发调用方读取同一已保存结果。
- 带版本标签的发布流程将源码归档及其校验和与 Maven 制品一起保留，并将两份源码文件纳入来源证明。

## 0.1.0-alpha.1

Longo 的首个 Developer Preview。

### JVM 框架

- 可嵌入的 Java Agent 运行时，提供与 Provider 无关的模型/工具循环、流式输出、结构化输出与明确的执行限制。
- Local Harness，提供类型化扩展、Session 管理、技能、治理与可观测的模型尝试。
- OpenAI、DeepSeek 和 Spring AI 适配器；HTTP 与 Java Session 客户端。
- 可选的 CompileFlow Durable 执行和 Managed 应用，支持 PostgreSQL 持久化、审批、恢复与外部效果核验。

### Longo Code

- 面向项目级软件开发任务的 Terminal、Browser 和 Desktop 入口。
- 由 Java 掌握执行、工作区隔离、审批、会话恢复与交付。
- 共用客户端协议与 Renderer，并明确运行时和打包边界。

### 兼容性与可用性

- 项目拥有的 Java 包和 Maven 坐标使用 `io.github.ohyusu.longo`。
- SDK 面向 Java 17+；Managed 和产品 Host 需要额外的运行条件。
- 当前为预发布版本；API 和实现细节仍可能变化。可选集成和平台分发有独立的验收要求。见 [发布标准](docs/reference/RELEASE_CRITERIA.zh.md) 和 [兼容性策略](docs/COMPATIBILITY_POLICY.zh.md)。
- 源码可用并不意味着已提供 Maven Central、npm 或签名安装包。按照 [README](README.zh.md) 从对应源码版本构建。
