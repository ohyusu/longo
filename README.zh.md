# Longo

[English](README.md) | 简体中文

**面向 JVM 的 AI Agent 框架与运行时**

[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

Longo 是一个开源 Java 框架，用于构建和运行 AI Agent。你可以在自己的应用中接入模型和 Java 工具，管理多轮会话；如果任务需要长时间等待，或在进程重启后继续运行，再引入持久执行能力。

Longo 还提供基于同一运行时构建的本地优先编码工作台 [Longo Code](docs/product/LONGO_CODE.zh.md)。

> 当前版本：`0.1.0-alpha.1`（开发者预览版）。本套文档描述当前检出的源码；需要固定版本时，请从 [GitHub Releases](https://github.com/ohyusu/longo/releases) 获取对应源码及其文档。接入前阅读[兼容性策略](docs/COMPATIBILITY_POLICY.zh.md)。

## 快速开始

安装 JDK 17 或更高版本，克隆仓库（也可以解压对应版本的源码发布包）。以下命令使用 macOS/Linux 上的 Maven Wrapper；Windows 下将 `./mvnw` 替换为 `mvnw.cmd`。在仓库根目录构建并运行订单查询示例：

```bash
./mvnw -B -ntp -pl :longo-example-quickstart -am install
./mvnw -q -pl :longo-example-quickstart exec:java
```

首次构建需要下载 Maven 依赖。这个示例不需要数据库、CompileFlow 或模型 API 密钥。它用固定响应的模型调用一个 Java 工具，标准输出包含下方最终答案，标准错误流还会输出 JSON 格式的运行事件：

```text
Order A-1 is paid.
```

完整代码见 [QuickstartApplication.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/QuickstartApplication.java)。接入实际业务时，将示例模型和工具替换为自己的实现即可。

## 编写一个 Agent

在应用中直接运行 Agent 时，依赖 `longo-api` 和 `longo-core`，再按需选用 `longo-openai` 或 `longo-deepseek` 等模型适配器。上述快速开始命令会将核心制品安装到本地 Maven 仓库；如需其他适配器，可单独构建。Maven groupId 为 `io.github.ohyusu.longo`。[接入第一个真实模型](docs/guides/FIRST_MODEL.zh.md)提供完整独立 Maven 工程、模型配置和结果判断示例。其他模块及服务部署见[模块布局](docs/architecture/PACKAGE_LAYOUT.zh.md)和[独立应用示例](examples/managed-application-standalone/README.zh.md)。

已有一个 `AgentModel model` 时，可以这样定义一个带只读工具的 Agent：

```java
Agent agent = Agent.builder()
    .id("order-assistant")
    .version("1.0.0")
    .instructions("Use lookupOrder for order status questions.")
    .model(model)
    .tool(Tool.builder("lookupOrder")
        .description("Look up one order")
        .inputSchema("""
            {"type":"object","properties":{"id":{"type":"string"}},
             "required":["id"],"additionalProperties":false}
            """)
        .outputSchema("""
            {"type":"object","properties":{
               "id":{"type":"string"},"status":{"type":"string"}},
             "required":["id","status"],"additionalProperties":false}
            """)
        .effect(EffectKind.READ_ONLY)
        .synchronous((invocation, context) ->
            ToolResult.successStructured(
                "Order A-1 is paid",
                "{\"id\":\"A-1\",\"status\":\"PAID\"}"))
        .build())
    .build();

try (AgentRunner runner = AgentRunners.create()) {
    AgentResult result = runner.run(
        agent, AgentRequest.text("What is the status of A-1?"));
    if (result.termination() != RunTermination.COMPLETED) {
        throw new IllegalStateException(result.termination().name());
    }
    System.out.println(result.text());
}
```

示例工具返回固定数据。实际应用应根据订单号调用自己的业务服务，并遵守业务访问权限。`EffectKind.READ_ONLY` 声明工具的作用，不会将 Java 代码隔离在沙箱中。

## 选择运行方式

| 需求 | 从这里开始 |
|---|---|
| 在 Java 应用内运行 Agent（JDK 17+） | 上述 `AgentRunner` |
| 管理多轮会话，配置工具、技能和上下文 | [Local 多轮会话示例](examples/longo-example-harness/README.zh.md) |
| 通过 HTTP 访问正在运行的 Local 会话 | [HTTP 与 Java 客户端](examples/local-session-standalone/README.zh.md) |
| 进程重启后恢复会话和任务 | [Managed 应用](examples/managed-application-standalone/README.zh.md)（JDK 21+、CompileFlow 和 PostgreSQL） |
| 在写入业务系统前要求审批 | [Managed 业务写入示例](examples/campaign-publish-consumer/MANAGED.zh.md) |

模型提出工具调用，运行时按照应用的策略校验并执行。会话历史和持久执行是两回事：提供 HTTP 接口或将对话保存到文件，并不意味着中断的任务能够恢复。如果外部操作可能已发生、但结果尚无法确认，Longo 会保留这种不确定性，而不是直接认定操作失败。

运行时设计见[架构指南](docs/architecture/README.zh.md)，各能力的组合方式和运行条件见[能力说明](docs/reference/CAPABILITY_COMPOSITION.zh.md)。

## Longo Code

Longo Code 为软件开发任务提供桌面、浏览器和终端界面。Java 宿主管理任务执行、工作区权限、审批、代码变更和验证结果，客户端不重复实现 Agent。

- [桌面端：从源码构建和启动](product/clients/desktop/README.zh.md)
- [终端：构建、配置模型和启动](product/clients/terminal/README.zh.md)
- [Web 界面](product/clients/web/README.zh.md)

桌面端源码构建需要 JDK 21+、Bun 1.3.14、Node.js 22.12.0+ 和[配套的 CompileFlow 制品](integrations/compileflow/README.zh.md)。具体构建命令、模型配置及平台要求见各客户端指南。目前客户端包尚未发布到 npm。

## 文档

- [文档与示例](docs/README.zh.md)：选择接入方式、使用会话、连接工具和部署服务。
- [架构与模块](docs/architecture/README.zh.md)：了解内核、Harness 和可选集成之间的关系。
- [贡献指南](CONTRIBUTING.zh.md)：构建、测试和提交修改。
- [变更日志](CHANGELOG.zh.md)、[发布流程](docs/RELEASING.zh.md)、[支持](SUPPORT.zh.md)及[安全政策](SECURITY.zh.md)。

运行默认 SDK 检查：

```bash
./mvnw -B -ntp verify
```

如需验证其他集成或产品模块，参照[贡献指南](CONTRIBUTING.zh.md)和[发布流程](docs/RELEASING.zh.md)中相应的 Maven profile。

## 许可证

[Apache License 2.0](LICENSE)。第三方归属声明见 [NOTICE](NOTICE)。
