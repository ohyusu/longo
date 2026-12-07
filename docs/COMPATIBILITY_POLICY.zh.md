# Longo 兼容性策略

[English](COMPATIBILITY_POLICY.md) | 简体中文

[公共 Java API 清单](reference/PUBLIC_API_BASELINE.txt) 列出 `scripts/release-modules.txt` 声明的 JAR 中受支持的类型、泛型签名、擦除后的描述符和常量。发布检查使用 JDK 17 生成该清单并与经审查的文件比较，同时验证清单中的每个类型（含嵌套类型）在对应发布 JAR 中均有生成的 Javadoc 页面。

## 公共 Java API

Longo 为每种公共契约指定支持级别。

| 级别 | 范围 | 演进 |
|---|---|---|
| Ring 0 | Agent 和 Kernel 因果契约 | 最严格的稳定性要求 |
| Ring 1 | 类型化 Harness 契约 | 增量变更 |
| Ring 2 | Capability、Governance 和适配器 | 版本化变更 |
| Ring 3 | 产品协议、CLI 加载（含 `AgentApplication`）和测试支持 | Preview |

使用 `io.github.ohyusu.longo.api` 中有文档说明的入口和官方适配器。[API 范围文件](../scripts/unsupported-public-api-prefixes.txt) 标明第一方实现类型及显式公共例外。Protocol 的 `json` 和 `decode` 包是内部包。API 掌握规范 wire 编码与校验，`api.wire` 仅暴露范围文件中列出的三个值类型。一个已发布 JAR 也可能没有受支持的应用类型。

`SessionHttpServer` 是 Ring 2 HTTP 入口。Local 和 Managed listener 使用相同的 v1 wire 格式及其已有 Session authority。Durable 恢复和 Managed 执行需要对应运行时。

每个发布 JAR 有稳定的 `Automatic-Module-Name`。`0.x` 期间，patch 版本保持二进制及源码兼容性。不兼容变更需要递增 minor 版本并提供迁移说明。自 `1.0` 起，此类变更需要 major 发布。弃用通常至少持续一个 minor 版本。新增可选接口行为必须兼容现有实现，例如通过默认方法或专用接口。

## 序列化和可观测契约

- `AgentEvent.schemaVersion()` 为事件信封版本。事件 code 的含义在同一 schema 版本内只能追加；改变已有含义需要新版本及迁移说明。
- Core model.response-observed 使用事件 schema 2，包含 contentDigestVersion=compileflow.message-content.v2 和 contentSha256。解释摘要必须同时具备两个字段；精确文本 code unit 和可选字段是否存在均属于摘要内容。未知或缺失的 digest 版本不能建立证据身份或重试权限。textCharacters 统计 UTF-16 unit。该事件观察返回的 response，不证明最终输出被采用或存储已提交。
- 发布 manifest 使用 compileflow-agent.release/v1；执行注册使用 cfa.execution-registration/1。已审查的技能及 Workspace 操作是这些语法中的显式策略和能力变体。拒绝不支持的版本 tag。
- File 和 PostgreSQL Session journal 使用 compileflow-agent-session-entry/5。拒绝不支持的 schema 和未知字段。
- Session journal 支持 head、绑定版本的有界分页以及固定大小的 append receipt（SessionHead、SessionCursor、SessionPage、SessionCommit）。调用者使用 SessionCursor.start(sessionId) 遍历，使用 head 进行乐观版本控制。
- JSON Schema dialect URI 是 Tool/最终输出身份的一部分。仅当校验行为和一致性测试与新 dialect 一起版本化时，支持新 dialect 才属于增量变更。
- Agent definition、admission manifest 和 `HarnessStepSnapshot` 的摘要是证据身份，而非不透明缓存。Governance attests 这些所有者身份，而不是重建平行的 Run/Turn snapshot。任何规范化变更都必须记为证据迁移。
- 错误 code 和 `RunTermination` 值供机器消费。不能静默将已有 code 复用于不同失败边界。

## 适配器兼容性

Provider、MCP、A2A、ACP、OpenTelemetry、存储和 CompileFlow 适配器独立发布支持的上游版本矩阵。升级上游协议或 SDK 不得改变 API/Core 掌握的循环、Effect 或取消语义。不支持的上游组合在适配器构建或派发时失败，而不是静默降级。

发布资格和消费者检查见 [发布指南（英文）](RELEASING.md)。
