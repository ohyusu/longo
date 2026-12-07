# 共同 Session 上的 ACP v1 接入层

[English](README.md) | 简体中文

`LongoAcpAgent` 投影现有 `SessionAccess` / `SessionHandle` authority。`AcpSessionFactory` 根据原 CREATE 回执和借用句柄打开 `AcpSessionBinding`。适配器拥有有界连接 map、活动 invocation 及资源关闭 fence。历史、命令回执、原 Turn/Run 身份和输出引用仍保存在共同 Session 中；不存在 ACP transcript 或第二套 Session 账本。

本 package 实现有限的 ACP **wire v1** Profile：`initialize`、通过 `session/new` 和 `session/prompt` 提交文本提示、`session/cancel` 及 `session/close`，使用 Host 定义的 Local 协作式 provider/READ Profile。不声称完整 ACP v1 conformance：[v1 Session setup](https://agentclientprotocol.com/protocol/v1/session-setup) 要求 stdio MCP 支持，而此 Profile 拒绝非空 MCP 配置。SDK 固定为 **0.80.0**，使用其公开 transport、schema、error 及 `acp-json-jackson3`；其 Agent/Session 行为层不拥有 Longo 取消，也不改写 Longo 结果。官方 SDK parent 的目标为 Java 17，已发布类的 major version 为 61。在 JDK 25 上用 `--release 17` 构建验证不等于 Java 17 执行矩阵。

- Host 授权绝对工作目录并提供固定 capabilities。客户端 cwd 是意图而非权限。非空 MCP 配置和附加 roots 在打开 Session 前拒绝。不公告 rich input、文件系统/终端委派、客户端审批、持久化/load/list/resume/fork 及 ACP v2。
- 文本块保留顺序与边界。每个受理的 prompt invocation 都有新内部命令键。交换不确定时查询该 invocation 的原键，绝不以替换键重提。ACP JSON-RPC ID 只关联消息。重复客户端请求可能创建新 Turn，不提供永久协议去重合同。
- 只投影共同 Session 中已提交的消息，以原 `OutputRef.outputId` 作为消息 ID。不承诺实时 token 流。同一 Session 提供后续历史，不同 Session 隔离。
- 取消接纳、逻辑 Turn 终止和实际拥有的本地操作退出是不同事实。`Resources.awaitStopped` 必须确认实际 operation/I/O/handler 退出；暴露 Future 完成或取消不足以证明。未知或非协作活动 fail closed。不保证任意远程动作已撤销或未执行。
- prompt 在入口、worker 调度之前预留其原 invocation。native 完成释放 prompt 接纳额度，先前 response/error writer scope 仍登记至完成。取消直接捕获原 invocation；SUBMIT 前观察到取消则返回 `cancelled`，不提交，也不编造 Turn/Run/provider outcome。SUBMIT 之后，ACP `cancelled` 要求该 binding 的原 CANCEL 命令为 APPLIED 且 Host 确认停止。精确原 `FAILED / model.cancelled-outcome-unknown` 可投影为协议 `cancelled`；`_meta` 携带 `longo.termination`、可用时的原 `longo.runId` 及可选 `longo.reasonCode`。对此取消结果，`longo.providerOutcome` 为 `UNKNOWN`。普通失败、拒绝/未确认取消或未确认物理停止仍为错误。完成先赢保持 `end_turn`。可选的 [`$/cancel_request`](https://agentclientprotocol.com/protocol/v1/cancellation) 通知被忽略，不替代原请求结果。
- 已接纳的 close 在入口阻止新工作，确认原 `closeNewWork` 命令 APPLIED，取消原活动 Turn，等待终态观察、实际拥有操作退出以及全部登记的 response/error writer scope 成功完成，再仅释放该 binding 拥有的资源并解除借用句柄。失败时保留 closing binding 及其原身份。全局 close 还等待进行中的 factory 和 worker 所有权处理，不关闭 Host 共享应用。传输终止或入站订阅处置不取消拥有的工作，也不证明其停止。

SDK 中 `sendMessage` 完成表示入队而非物理写出。成功 `session/close` 响应在原 prompt 响应和前序 updates 之后，经同一有序输出 writer 发送。独立 Host 运行至 stdio EOF 排空未决请求/输出，再处置接入层与应用。直接调用 `close()` 是资源处置，可能丢弃 SDK 排队写入，不是交付确认。

SDK 当前有无界 stdio 出站队列。本 package 是有限可信本地 peer Profile，不是恶意 peer 容量资格。它以单个有界 worker 池替换 SDK 同步 handler 调度器。Session 接纳限制 prompt/factory 工作；一个不等待的控制许可限制阻塞 close。并发 close 未获许可时，在改变该 Session fence 前返回 `INTERNAL_ERROR / CONTROL_CAPACITY`。取消在入口运行，不等待 prompt worker。Host 示例独立约束 provider worker 和 operation tracking。潜在 tool 所有权在交付模型结果前登记；尚未派发的计划操作保守地阻止停止确认。

使用 `scripts/verify_acp_application.py` 运行 [examples/acp-standalone](../../../examples/acp-standalone/README.zh.md) 的独立应用消费者。单元覆盖还约束不确定接纳、拒绝取消、完成先赢的取消、物理退出延迟、待定输出投影及创建/关闭竞争。外部消费者使用公开制品与真实 SDK stdio transport，而非模块测试类。

ACP v2 仍是长期适配目标，未从完整目标移除。官方[协议 README](https://github.com/agentclientprotocol/agent-client-protocol/blob/main/README.md) 将 v1 标为 stable；[v2 文档配置](https://github.com/agentclientprotocol/agent-client-protocol/blob/main/docs/docs.json) 将 v2 标为 Draft。[SDK 0.80.0 release 源码](https://github.com/agentclientprotocol/java-sdk/tree/v0.80.0) 是所选稳定实现。协议特有内容及 capabilities 留在接入层，共同 Session authority 不耦合于 v1。
