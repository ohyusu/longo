# 变更日志

[English](CHANGELOG.md) | 简体中文

## 尚未发布

- 启用模型调用记账时，预留一次调用额度后、实际请求模型前，再次检查取消和截止时间。如果运行时在请求发出前停止，`ModelAttemptStore.cancelBeforeDispatch` 记录零用量；并发调用方读取同一已保存结果。
- 带版本标签的发布流程将源码归档及其校验和与 Maven 制品一起保留，并将两份源码文件纳入来源证明。

## 0.1.0-alpha.1

Longo 的首个开发者预览版。

### JVM 框架

- 可嵌入 Java 应用的 Agent 运行时，支持不同模型服务、工具调用、流式和结构化输出，以及执行预算。
- Local Harness，支持类型明确的扩展接口、会话管理、技能、策略检查和模型调用计量。
- OpenAI、DeepSeek 和 Spring AI 适配器，以及 HTTP 服务和 Java 会话客户端。
- 可选的 CompileFlow 持久执行集成和 Managed 应用，支持 PostgreSQL 存储、审批、恢复及外部操作结果核验。

### Longo Code

- 为软件开发任务提供终端、浏览器和桌面界面。
- Java 宿主管理执行、工作区隔离、审批、会话恢复和交付。
- 客户端共享协议及渲染层，运行时和打包各自独立。

### 兼容性与可用性

- Longo 的 Java 包名和 Maven 坐标使用 `io.github.ohyusu.longo`。
- SDK 支持 Java 17+；Managed 和产品宿主有额外的运行要求。
- 预览版的 API 和实现细节可能变化。可选集成和各平台安装包有各自的发布要求。见 [发布标准](docs/reference/RELEASE_CRITERIA.zh.md) 和 [兼容性策略](docs/COMPATIBILITY_POLICY.zh.md)。
- 源码可用并不意味着已提供 Maven Central、npm 或签名安装包。按照 [README](README.zh.md) 从对应源码版本构建。
