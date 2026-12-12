# Longo 兼容性策略

[English](COMPATIBILITY_POLICY.md) | 简体中文

[公共 Java API 清单](reference/PUBLIC_API_BASELINE.txt) 列出 `scripts/release-modules.txt` 声明的 JAR 中受支持的类型、泛型签名、擦除后的描述符和常量。发布检查使用 JDK 17 生成该清单并与经审查的文件比较，同时验证清单中的每个类型（含嵌套类型）在对应 Javadoc 附件中均有生成的页面。

## 公共 Java API

Longo 为每种公共契约指定支持级别。

| 级别 | 范围 | 演进 |
|---|---|---|
| Ring 0 | Agent 和 Kernel 因果契约 | 最严格的稳定性要求 |
| Ring 1 | 类型化 Harness 契约 | 增量变更 |
| Ring 2 | Capability、Governance 和适配器 | 版本化变更 |
| Ring 3 | 产品协议、CLI 加载（含 `AgentApplication`）和测试支持 | Preview |

使用 `io.github.ohyusu.longo.api` 中有文档说明的入口和官方适配器。[API 范围文件](../scripts/unsupported-public-api-prefixes.txt) 标明第一方实现类型及显式公共例外。Protocol 的 `json` 和 `decode` 是内部包。API 负责规范协议编码与校验，`api.wire` 仅暴露范围文件中列出的三个值类型。一个已发布 JAR 也可能没有受支持的应用类型。

`SessionHttpServer` 是 Ring 2 HTTP 入口。Local 与 Managed 监听器使用相同的 v1 协议格式，分别沿用各自已有的会话受理服务。Durable 恢复和 Managed 执行需要对应运行时。

每个发布 JAR 有稳定的 `Automatic-Module-Name`。`0.x` 期间，patch 版本保持二进制及源码兼容性。不兼容变更需要递增 minor 版本并提供迁移说明。自 `1.0` 起，此类变更需要 major 发布。弃用通常至少持续一个 minor 版本。新增可选接口行为必须兼容现有实现，例如通过默认方法或专用接口。

## 序列化和可观测契约

- `AgentEvent.schemaVersion()` 表示事件外层结构版本。在同一 schema 版本内只能新增事件码；改变已有含义需要新版本及迁移说明。
- Core model.response-observed 使用事件 schema 2，包含 contentDigestVersion=compileflow.message-content.v2 和 contentSha256。解释摘要必须同时具备两个字段；精确文本 code unit 和可选字段是否存在均属于摘要内容。未知或缺失的 digest 版本不能建立证据身份或重试权限。textCharacters 统计 UTF-16 unit。该事件观察返回的 response，不证明最终输出被采用或存储已提交。
- 发布 manifest 使用 compileflow-agent.release/v1；执行注册使用 cfa.execution-registration/1。已审查的技能及 Workspace 操作是这些语法中的显式策略和能力变体。拒绝不支持的版本 tag。
- File 和 PostgreSQL Session journal 使用 compileflow-agent-session-entry/5。拒绝不支持的 schema 和未知字段。
- Session journal 支持 head、绑定版本的有界分页以及固定大小的 append receipt（SessionHead、SessionCursor、SessionPage、SessionCommit）。调用者使用 SessionCursor.start(sessionId) 遍历，使用 head 进行乐观版本控制。
- JSON Schema dialect URI 是 Tool/最终输出身份的一部分。仅当校验行为和一致性测试与新 dialect 一起版本化时，支持新 dialect 才属于增量变更。
- Agent definition、admission manifest 和 `HarnessStepSnapshot` 的摘要是证据身份，而非不透明缓存。Governance 对这些原始标识进行证明，而不是另行构造一份 Run/Turn 快照。任何规范化变更都必须记为证据迁移。
- 调用方可以根据错误码和 `RunTermination` 自动判断结果。不得将已有错误码改用于另一种失败。

## 适配器兼容性

各适配器分别说明支持的上游版本及限制，参阅[模型服务](reference/PROVIDER_CONFORMANCE.zh.md)、[MCP](../integrations/longo-mcp/README.zh.md)、[ACP](../product/protocols/longo-acp/README.zh.md)、[OpenTelemetry](reference/OPENTELEMETRY.zh.md)、[PostgreSQL](reference/POSTGRES_SESSION.zh.md)及[CompileFlow](../integrations/compileflow/README.zh.md)。目前未提供内置 A2A 适配器。升级上游协议或 SDK 必须保留 API/Core 的执行循环、Effect 和取消语义；拒绝不支持的组合，不静默降级。

发布资格和消费者检查见 [发布指南](RELEASING.zh.md)。
