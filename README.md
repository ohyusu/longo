# Longo

**AI Agent Framework & Runtime for the JVM**

[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

Longo 是独立维护的开源 Java 框架，用于在 JVM 上构建和运行 AI Agent。你可以把模型调用、工具和会话直接嵌入现有 JVM 应用。需要跨进程恢复、外部审批或托管服务时，可引入持久运行与服务模块。

第一方产品 **Longo Code** 将这些能力用于软件开发任务，提供终端、Web 和桌面入口。它把代码变更、检查结果和交付状态与实际执行记录关联起来。

> 当前版本为 `0.1.0-alpha.1` / Developer Preview，请从源码构建。公共 API 仍可能调整；正式制品、平台支持和运行保证以对应版本的发布说明为准。

## 快速开始

准备 JDK 17+，在仓库根目录构建示例及其依赖，然后运行示例。

```bash
./mvnw -B -ntp -pl :longo-example-quickstart -am install
./mvnw -q -pl :longo-example-quickstart exec:java
```

仓库自带 Maven Wrapper。首次构建需要下载依赖；默认测试和这个示例不需要云端模型凭据。示例运行一个查询订单的工具循环，最后输出：

```text
Order A-1 is paid.
```

从 [QuickstartApplication.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/QuickstartApplication.java) 开始修改自己的工具。更多入门示例包括：

| 场景 | 示例 |
|---|---|
| 最小文本 Agent | [MinimalTextAgent.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/MinimalTextAgent.java) |
| JDK `Flow` 事件流 | [StreamingAgent.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/StreamingAgent.java) |
| 显式会话状态 | [StatefulAgent.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/StatefulAgent.java) |
| 结构化最终输出 | [StructuredOutputAgent.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/StructuredOutputAgent.java) |
| 最终结果检查 | [FinalizationAgent.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/FinalizationAgent.java) |
| 多轮会话 | [Local 两轮入门](examples/longo-example-harness/README.md) |

安装同仓制品后，可以指定主类运行其他示例：

```bash
./mvnw -q -pl :longo-example-quickstart \
  -Dexec.mainClass=io.github.ohyusu.longo.example.quickstart.StreamingAgent \
  exec:java
```

## 选择接入方式

| 需求 | 入口 | 运行条件与边界 |
|---|---|---|
| 在 Java 应用内运行工具循环 | `Agent`、`AgentRunner` | JDK 17+；进程内执行，不依赖数据库或 CompileFlow |
| 管理多轮会话和扩展能力 | `HarnessAgent` | 显式管理 Session、Turn、工具选择、上下文和预算 |
| 从其他进程访问 Local Session | [HTTP / Client 示例](examples/local-session-standalone/README.md) | 通过共同 Session API 访问原 owner；HTTP 本身不提供重启恢复 |
| 发布可恢复的业务 Agent | [Managed 应用](examples/managed-application-standalone/README.md) | JDK 21+、配对 CompileFlow 制品、PostgreSQL 与发布配置 |
| 接入审批和业务写入 | [Managed READ / WRITE 示例](examples/campaign-publish-consumer/MANAGED.md) | 宿主提供当前身份和资源权限；业务适配器提供写入与原业务凭证查询 |
| 使用软件开发工作台 | [Longo Code](docs/product/LONGO_CODE.zh.md) | 由 Java Product Host 管理执行、工作区和交付，客户端展示和提交用户操作 |

默认 Maven 构建包含 SDK、Local Harness 及其适配器。Managed 和产品 Host 使用显式 Maven profile；仓库中的全部模块不等于嵌入式应用的运行依赖。完整接入说明见[企业接入指南](docs/reference/ENTERPRISE_ADOPTION.zh.md)和[能力与运行条件](docs/reference/CAPABILITY_COMPOSITION.zh.md)。

## 运行语义

- **工具调用有明确归属。** 模型声明、运行时绑定、实际调用和返回值关联到同一次调用，输入与输出在各自边界接受校验。
- **超时保留真实状态。** 外部操作可能已发生而结果无法确认时，运行时保留 `UNKNOWN`；恢复逻辑据此决定核验或等待。
- **每一步使用确定的配置。** Harness 在执行前固定模型、上下文、工具和运行参数，后续配置变化作用于后续步骤。
- **会话与持久恢复各有职责。** 会话保存对话和命令事实；跨进程恢复、租约和外部效果恢复由可选 Durable 集成承担。
- **宿主掌握执行权限。** Java 工具运行在宿主进程权限下。技能正文、模型输出和远端工具说明不能自行授予执行资格。

架构层次、扩展约束和具体合同见[架构文档](docs/architecture/README.md)。

### 最小 API

下面的 `model` 由应用通过相应模型适配器创建；完整可运行代码见 [QuickstartApplication.java](examples/longo-example-quickstart/src/main/java/io/github/ohyusu/longo/example/quickstart/QuickstartApplication.java)。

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
}
```

`EffectKind` 描述工具是否可能修改外部状态；幂等、重试、审批和结果核验由对应的宿主或恢复契约表达。

## 会话与业务示例

入门应用以快速开始中的公共 API 为准。以下独立消费者与参考包还包含同版本的协议、部署及验收程序；它们可以使用第一方内部编码器生成精确验证材料，但这不是应用扩展契约。业务代码应使用[受支持的公共 API](docs/COMPATIBILITY_POLICY.md)，不要复制这些内部验证依赖。

| 任务 | 示例与说明 |
|---|---|
| 发布独立 Local / Managed 应用 | [Research 应用](examples/managed-application-standalone/README.md) |
| 调用现有 Java 只读业务 | [Enterprise READ](examples/enterprise-read-standalone/README.md) |
| 组合业务读取、审批和写入 | [营销发布](examples/campaign-publish-consumer/MANAGED.md) |
| 为不同会话选择技能 | [Local Skills](examples/skills-standalone/README.md) |
| 接入 ACP 客户端 | [ACP stdio](examples/acp-standalone/README.md) |
| 接入宿主允许的 MCP 工具 | [MCP stdio](examples/mcp-standalone/README.md) |
| 委派给子 Agent 并采用结果 | [Child Session](examples/child-session-standalone/README.md) |
| 显式使用、纠正和撤销记忆 | [Local Memory](examples/memory-standalone/README.md) / [Managed Memory](examples/managed-memory-standalone/README.md) |
| 限制历史工具文本的请求大小 | [Context 预览](examples/context-preview-standalone/README.md) |
| 准备检索和异步摘要 | [Context 操作](examples/context-operation-standalone/README.md) |
| 从已提交的历史前缀继续 | [Session 分支](examples/session-fork-standalone/README.md) |
| 核实外部操作的原始结果 | [Durable 运维](docs/reference/DURABLE_OPERATIONS.zh.md) |

各示例说明自己的运行条件和验证范围。Local owner 默认最多累计接纳 64 个 Session，共同 Session API 默认每个 Session 最多累计接纳 128 个 Turn；关闭句柄不回补累计额度。生命周期与预算见 [Local Session 说明](examples/local-session-standalone/README.md#local-lifetime-budgets-and-ownership)。

## Longo Code

### 从源码启动桌面端

准备 Bun 1.3.14、Node.js 22.12.0+、JDK 21+，以及[配对的 CompileFlow 制品](integrations/compileflow/README.md)。Node.js 用于 Electron 安装器与 CLI。当前 Desktop 源码启动器的 Local 和 Managed 模式都装配完整产品依赖图，需要 JDK 21+；Git resource worker 的独立 JDK 配置见[运行条件](docs/reference/CAPABILITY_COMPOSITION.zh.md#5-host-配置)。

在 macOS / Linux 的仓库根目录执行：

```bash
cd product/clients/web
bun run prepare:client

cd ../desktop
bun run prepare:client
node node_modules/electron/install.js
LONGO_HOST_LAUNCHER="$PWD/../../../scripts/run-source-web-host.sh" bun start
```

`prepare:client` 使用固定锁文件并保持依赖安装脚本关闭；随后仅运行锁定 Electron 包自带的安装器，下载并校验当前平台的 Electron runtime。首次准备需要访问其下载服务。

源码启动器会构建 Java 产品装配和 Renderer。桌面外壳与浏览器端共用 Renderer；会话、审批、变更和验证状态由 Java Host 提供。首次构建可能需要数分钟，详细开发与 smoke 命令见 [Desktop README](product/clients/desktop/README.md)。

### 配置模型

已经构建并安装 Terminal 产品后，使用 `longo` 命令配置模型和凭据，例如：

```bash
longo configure --provider deepseek --model deepseek-flash --reasoning-effort auto
longo auth login deepseek
longo doctor --check-credential
longo --web
```

Web 和 Desktop 提供产品会话界面。Terminal 包提供启动、配置和诊断命令，交互式 TUI 使用 App 协议。启用 Session authority 时，运行 `longo --web` 打开会话。

可选 Provider 由当前产品包决定；模型目录、配置文件和凭据管理规则见 [Product Host](docs/reference/PRODUCT_HOST.zh.md)。凭据通过系统凭据存储或 Provider 环境变量提供。当前客户端包保持 private，源码仓库不提供 npm 安装入口。

## 构建与验证

| 范围 | 命令 |
|---|---|
| 默认 SDK 验证 | `./mvnw -B -ntp verify` |
| 一个模块及其依赖 | `./mvnw -B -ntp -pl :artifact-id -am test` |
| 文档 | `python3 scripts/verify-documentation.py` |
| 默认装配依赖闭包 | `python3 scripts/verify-reactor-closure.py` |
| Managed 产品依赖闭包 | `python3 scripts/verify-reactor-closure.py --profiles managed-product` |
| 产品 Host 与 Web | `./mvnw -Pmanaged-product -pl :longo-web -am clean install` |
| 独立 Managed Service | `./mvnw -Pcompileflow-durable -pl :longo-service -am clean install` |
| CompileFlow Process bridge | `./mvnw -Pcompileflow-integration verify` |
| Durable 一致性验证 | `./mvnw -Pcompileflow-durable,compileflow-durable-conformance -pl :longo-durable-conformance -am test` |

CompileFlow 集成需要从指定源码版本安装所需的 `2.0.0-SNAPSHOT` 制品。`managed-product` 与 `compileflow-durable` 选择其一；`compileflow-durable-conformance` 附加故障验证，`desktop-product-providers` 附加产品 Provider。

当前版本的 CompileFlow 提交固定在 [upstream.ref](integrations/compileflow/upstream.ref)。本地构建 Managed 或 Desktop 前，请按[配对构建说明](integrations/compileflow/README.md)安装该提交的制品。[配对构建](.github/workflows/compileflow-upstream.yml)固定上游源码和制品摘要。发布步骤、独立消费者验证、平台验证和外部服务门禁见[发布流程](docs/RELEASING.md)。

## 模块

| 职责 | 模块 |
|---|---|
| 依赖管理 | `longo-bom` |
| Agent API 与执行内核 | `longo-api`、`longo-core` |
| 会话与扩展装配 | `longo-harness`、`longo-extension` |
| 策略与技能 | `longo-governance`、`longo-skills` |
| 模型适配器 | `longo-openai`、`longo-deepseek`、`longo-spring-ai` |
| 会话存储 | `longo-session-file`、`longo-session-postgres` |
| 共同协议与编码 | `longo-protocol`、`longo-session-codec` |
| 远程会话访问 | `longo-http`、`longo-client` |
| 诊断与观测 | `longo-diagnostics`、`longo-opentelemetry` |
| 开发与测试 | `longo-cli`、`longo-testkit` |
| 可选集成与产品 | `integrations/`、`services/longo-service`、`product/` |

精确的公开 API、内部协作类型和包职责见 [Package Layout](docs/architecture/PACKAGE_LAYOUT.zh.md)。发布制品以 [release-modules.txt](scripts/release-modules.txt) 为准；产品、示例和仍在孵化的能力有各自发布边界。

## 文档与贡献

- [文档导航](docs/README.md)
- [贡献指南](CONTRIBUTING.md)
- [发布标准](docs/reference/RELEASE_CRITERIA.zh.md)与[兼容性策略](docs/COMPATIBILITY_POLICY.md)
- [支持说明](SUPPORT.md)与[安全问题报告](SECURITY.md)

## License

[Apache License 2.0](LICENSE)。第三方归属信息见 [NOTICE](NOTICE)。
