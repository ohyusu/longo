# MCP Client / Local READ

[English](README.md) | 简体中文

`longo-mcp` 将应用拥有的本地 MCP server 连接到现有 `ToolProvider`。它实现现代 **2026-07-28 stdio client**。不存在 MCP Session 或初始化握手；应用继续使用共同 Longo Session/Turn/Run API。

该可选模块实现有界 Local READ Profile，而非完整 MCP 资格。公开边界要求当前授权、首次写入取消、有限容量、禁止自动重放及经确认的本地清理。独立消费者将其夹具中声明的固定官方 TypeScript server 作为互操作 peer，而非生产 sidecar。

通过独立公开消费者和受控官方 MCP peer 评估此 Profile，不授予 Managed WRITE 执行或生产部署资格。

## Host 装配

创建精确 `McpServerSpec` 和应用拥有的 `McpAccessPolicy`，打开 `McpToolProvider` 并传给 `AgentHarness.builder().toolProvider(provider)`。Harness 借用 provider。关闭 MCP provider 前先关闭 Session owner。

- `authorizeStart` 是首个外部操作。必须授权精确的绝对可执行文件、argv、cwd、环境和不可变 server 应用/package 摘要。除入口脚本外还需检查实际解析出的 package 文件，声明 SDK 版本不足以证明。授权拒绝时不发生探测、依赖安装或子进程启动。适配器直接使用 argv，清除继承环境，从不自行调用 shell 或 npm installer。
- `localToolName` 只为当前 Step 选择 Host 已知 READ tool。将期望远端名称、输入/输出 schema 和 descriptor 摘要固定到具备资格的应用 package。远端 `readOnlyHint`、描述、TTL 或 `cacheScope` 无法授予 READ authority。空选择隐藏 tool。返回的 tool 实例冻结该 Step 的 binding。
- `authorizeCall` 使用**原** `ToolInvocation` 检查当前权限。即使目录已缓存，也在派发前立即运行于 writer。将其实现为有界、线程安全的 Host 检查；它不是网络授权协议或新权限账本。
- provider 的 `ContributionIdentity` 属于 Host runtime。可执行语义或策略语义变化时修改其 revision 或 Host generation。每次调用仍独立检查当前权限。

独立示例演示这些检查、固定 package 完整性、一个 owner 的两个 Session，以及连接受控 SSE 的真实适配器，不测量线上模型质量。

## 协议与结果合同

Discovery 必须确认 2026-07-28 及 Tools 支持。每个请求携带固定版本、客户端身份和空客户端 capabilities。不执行旧版回退、自动重连或重放。JSON-RPC request ID 是有界连接关联 ID，绝非业务幂等键。

适配器在首次可能写入前原子排列 NEW 与 DISPATCHED/CANCELLED 的先后。NEW 阶段取消先赢表示零请求字节。派发后部分写入、响应丢失、等待中断或内部超时产生 UNKNOWN/STOP。原已完成响应优先于后来取消/截止。取消发送原 ID 的通知；发送不证明远端工作退出或 sibling 被取消。

正常 `complete` 结果保留有序文本及可选对象 `structuredContent`。远端类似控制指令的文本和 URI 字符串仍为数据。普通纯文本 `isError` 结果是已知失败反馈；模型可以回应该明确反馈。当前公开 Tool result algebra 无法在失败上保留结构化 JSON：带 structured content 的 `isError` 显式为不支持/UNKNOWN/STOP，而非静默截断。

派发后收到 MRTR `input_required`、Tasks 和 rich/resource 结果部分，明确判为不支持/UNKNOWN/STOP。不创建 input response、自动 URI fetch、synthetic Wait、WRITE binding 或 retry。空客户端 capabilities 也使符合规范的 server 可以拒绝需要本客户端未实现 capabilities 的交互。server-to-client JSON-RPC 请求使连接失败；本客户端从不发送 JSON-RPC 响应。

模块 I/O 请求预算从 handler 接纳开始，包括其自有队列。共同 Kernel 仍是 Run 取消、截止及终止的 authority。该 package 不改变现有 Run 取消、RunStop 及非预期异常语义。其 Tool timeout 合同在已接纳 handler 没有权威结果时保留不确定性并停止自动 continuation；相应跨层回归属于本次交付，而不是额外宽限期假设。

## 上限与所有权

首个 Profile 有意固定以下有限上限：

| 资源 | 上限 |
| --- | --- |
| Adapter worker / 等待任务 | 4 / 32 |
| 活跃 wire 请求 | 32，包含可选 subscription |
| 出站队列 | 64 项，预留 32 个取消槽 |
| Request ID | 一个连接生命周期 4096 个；永不复用 |
| 单个 UTF-8 JSONL 帧 | 1 MiB，深度 64，拒绝重复字段 |
| 一个完整目录 | 128 个 tool / 32 页 / 4 MiB |
| 目录 TTL | 缺失即无缓存；最多 60 秒 |
| 进程 stdout / stderr 生命周期预算 | 64 MiB / 1 MiB |
| 请求 / close 时长上限 | 最多 5 分钟 / 30 秒 |

这些上限计量本地拥有的工作与协议交换，而非远端执行中的 handler。TTL 及带 scope 的 `listChanged` 只影响下一 Step。刷新失败绝不返回过期数据。发布任何目录前验证全部页面。缓存状态留在一个精确的 launch/policy 实例内。

正常 close 封闭接纳，如实结算未决交换，通过自有 writer 发送 stdin EOF，在一个 close 预算内等待。必要时升级为仅终止其自有进程。成功要求实际进程退出以及 writer/stdout/stderr/adapter-worker 终止。失败 close 报告 `mcp.close-unconfirmed`；重试 close 可完成同一 owner 的关闭。取消的 future、排队的取消消息或已死亡进程均不足以单独证明完整本地清理。进程退出永不证明远端或业务回滚。

范围之外：MCP Server export、HTTP/OAuth、多租户凭据、Resources/Prompts authority API、旧版兼容、Roots/Sampling/Logging、WRITE/Managed、Tasks 和持久 MRTR 恢复。
