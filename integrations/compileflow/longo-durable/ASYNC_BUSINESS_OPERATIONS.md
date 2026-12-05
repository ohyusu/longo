# 普通异步业务操作与 Durable Tool 的边界

## 源码核实

当前 `DurableToolExecutor.execute(ToolInvocation, DurableEffectContext)` 返回一次权威 `ToolResult`。
`DurableToolBinding` 的 manual、retry、reconcile 描述该 Effect 在故障后的恢复策略。reconcile 不是普通业务 pending 的状态查询循环。

`DurableAgentContinuation.Route` 的固定目的地为 STEP、PROVIDER、ADMISSION、APPROVAL、QUESTION、TOOL、FINALIZATION、DONE。
interaction 字段仅对 APPROVAL / QUESTION 合法。`DurableAgentFrame` 使用显式 schemaVersion，Plain / Managed 的精确图源码和 deployment identity 随准备输入冻结。
Managed Child collect 已能在同一前台 Tool occurrence 上组合 prepare / Wait / accept；普通 Host / legacy Inbox 的 Approval / Question 则有各自专用 Wait。支持 RESPOND 的 registered Session 当前 interaction 接口只支持 toolApproval，question binding 会在部署阶段被拒绝；共享 wait-description 识别 Question 不等同该 Session 已开放 Question 命令。当前缺少的是任意普通 Tool 返回 pending 后自动挂起原 Agent 图的**统一公共契约**，不是所有异步都必须新建独立 Run。

如果 `enqueue_job` 的成功边界明确只是“持久受理”，返回已受理的 jobRef 可以是合法 SUCCEEDED；不得把尚未达到该 Tool 成功契约的业务 pending 伪装成完成。

因此不能通过以下改法伪装通用异步能力：

- 从同步 executor 返回 UNKNOWN，然后用 reconciliation 轮询正常业务进度。
- 将业务 pending 编码成成功文本，让模型推测何时再查询。
- 在同步 Effect 中无限等待 Future 或睡眠轮询。
- 额外建立同义的 Run / lease / retry 队列或修改已有 Frame 私有字段旁路流程。

## 独立业务 Run 示例

独立 consumer 位于 [durable-async-operation-standalone](../../../examples/durable-async-operation-standalone/README.md)。

它直接消费公开 CF artifacts，用一张应用业务图组合：

1. **prepare Effect**：校验真实原 Run / Effect，持久冻结 Request，派生 operationId。只保存业务请求，不执行长操作。
2. **原生 Wait**：注册冻结绝对 deadline 与 receiptDigest 输出；CF 自己原子提交 Wait 和通知。
3. **原生 Outbox**：只有收到 WAIT_COMMITTED 的受信任接收端才可受理原业务操作。首次受理重新检查业务权限与原 deadline；重复 event 不重新派发。
4. **精确业务回调**：记录不可变原 receipt，再使用 expectedRunId 与原加密 Wait capability 完成 native Wait。相同回调可重放，身份不符或相反结果拒绝。
5. **adopt Effect**：按已提交 WaitOutcome 读取并采用精确原 receipt。重启不重新创建请求、不刷新截止、不重新执行业务；迟到 receipt 保留为外部事实，但不翻转 TIMED_OUT。

业务 receipt、原生 Wait 裁决和最终采用是三个不同事实。回调先提交业务 receipt，再调用 `completeWait`，两步不在同一事务中。若原生 Wait 尚无已完成裁决，而完成调用取得 Run/Wait 锁后读取的权威时间已到达原 deadline，即使 receipt 已保存，也不能据此把原生超时改成完成。若 Wait 已按原生权威时间裁决为 COMPLETED，在原 Run/Wait 事实仍保留时，相同 canonical payload 可以在 deadline 之后重放；冲突 payload 仍被拒绝，后续是否继续执行由原 Run 状态决定。`resolvedAt` 是取得锁后读取的数据库权威时间，不是 JDBC commit 的完成时刻。`completeWait` 返回的 Run 状态不等于业务结果已经被 adopt。

接入方必须用原 operation、receipt 和 Wait capability 重试未获确认的完成请求。业务 receipt 可以独立留存供审计，但它本身不是新的可靠投递队列；不能在仅保存 receipt 后声称原生 Wait 已完成，也不能为重试另建 Run 或重新派发业务。

Request / Prepared / Receipt / Outcome 使用强类型不可变记录。摘要使用严格 UTF-8 和带长度前缀的编码，拒绝非法 Unicode；进入 PostgreSQL 的业务文本同时拒绝 NUL。`implementationDigest` 在本例中是应用冻结声明，生产宿主仍须将声明绑定到准确部署工件，示例不自动证明 JAR 内容。
示例 operationId 绑定原 Run / prepare Effect，其幂等范围是原 occurrence；跨新 Run 的退款、发票等业务去重必须另由业务意图键定义。
CF 管理全部执行、Outbox 交付和超时；示例业务账本只保留应用事实。它没有新增通用 runtime 或应用调度器。

## 验收与证据边界

`verify.py` 使用十二个独立 JVM 和一个专用真实 PostgreSQL 数据库，输出机器可读 evidence。保留原 30 项检查，增加 1 项同 Run 并发准备身份检查及 22 项原生 Effect 崩溃恢复检查；读取实际 summary 才代表一次运行已通过。
目标验收覆盖原生 Wait、Outbox 在受理后 ACK 丢失的重投、原 Run 恢复、重复/冲突/错误身份回调、历史按时完成后的晚恢复、超时后不采用迟到结果，以及已到期请求禁止派发。

新增的四对故障/恢复 JVM 覆盖 prepare、adopt 各自的两个不同窗口：业务 ledger 已 commit 而 Action 尚未返回；真实 Store `recordEffectResult` 已返回 ACCEPTED 而 worker 尚未收到 ACK。前者必须由原生租约回收产生 UNKNOWN，并由冻结 RETRY 策略调度**同一 Effect** 的 attempt 2；后者必须读取原 canonical result，保持 attempt 1 且不重入对应 Action。两者均验证原 Run、完整 Prepared/Outcome 摘要、原输入 envelope、业务 deadline、唯一 Wait 和单次业务受理。

观察器只在实际 `EffectInvocation.current()` 范围记录入口/提交；Store proxy 先真实委托，绝不假造回执。`Runtime.halt` 的指定退出码与进程 PID 由父进程校验。CF 自己完成 lease、UNKNOWN、RETRY 和 continuation；测试不写 CF 表，也不把不确定结果声明成 NOT_EXECUTED。数据库原始 attempt/canonical result 与 Journal 事实保留在结果中，直接 ledger replay 的旧检查仍单独命名。

四个窗口都有精确边界：它们验证进程死亡及 ACK 交回调用方前的中断，不等同模拟数据库主从切换、磁盘损坏或任意真实第三方系统的网络语义。报告的兼容字段 `wait_before_restart` 实际采样于**恢复 JVM 启动 CF workers 之前**，据此区分 Wait 已存在与尚未首次创建；它不是退出前的即时快照。恢复始终使用原 Prepared。

`verify-callback-ack.py` 单独验证回调确认边界。每个场景使用 setup、fault、recover 三个独立 JVM：先真实准备并关闭 workers，再在回调边界注入专用响应异常，正常释放资源并退出，最后由新 JVM 恢复。两个场景都跨过冻结的原 deadline：receipt 已提交而 Wait 未完成时按原生超时处理；Wait 已按时完成时保留原裁决并采用原结果。它验证受控响应失败与跨 JVM 恢复，不声称强制进程死亡、真实网络丢包或 JDBC commit 响应丢失。该门禁的实际运行结果与 `verify.py` 的 53 项分开记录。

验收使用本地可控业务 ledger 模拟一个持久接受 operationId 的外部服务，没有调用真实第三方 SaaS、付款或发布接口。
测试结果不能将整个真实外部写响应丢失矩阵提升为完成。读取实际生成的 summary.json 才能确认一次验收是否成功；源码存在或编译通过不能替代运行证据。

## 后续通用 Tool 挂起的完整演进面

只有产品明确需要在现有 Agent 的一次 Tool call / Tool batch 内原地持久等待、回调后回到同一 causal loop 并只提交一次最终 ToolResult，且专用 Question / Child 路径或独立业务 Run 无法满足业务模型时，才应把以上组成提升为公开 Tool 协议。保留旧同步 API，新增互斥的 async binding 模式并纳入 identity；一次完整演进至少包括：

| 面 | 必须同时成立的约束 |
| --- | --- |
| 公共 binding | 区分终态 result 与 accepted-pending，冻结 async implementation 身份与查询/回调权限 |
| Frame 与 native 状态 | 保存原 Tool call/index、prepare/adopt Effect、operation、请求/实现/协议摘要、deadline 与 evidence 引用；实际改变 Frame/Continuation 字段或语义才显式升 schema 并保留旧执行版本。若像 Child collect 使用新的 typed native 变量且 Frame 字节语义不变，可保留当前 Frame4，但仍须更换图/部署/async 协议身份 |
| Continuation | 添加封闭目的地与状态不变量，不借 UNKNOWN 或 approval/question 字段 |
| 两张固定图 | Plain / Managed 共同提供 prepare / Wait / adopt 路径；精确源码和发布材料同步 |
| ExecutionRequirement | 当前 FRAME_SCHEMA=4；create 的 writer schema fence 拒绝漂移。新模式的 ExecutionRegistration、图/部署/协议 identity 与支持的 reader/writer 版本作为一个发布闭包验证；旧宿主不能把新模式当旧同步 binding 执行 |
| wait-description / destination | 两图的 typed native 变量、原 Wait 描述、Outbox attributes 和目的地接收契约同步升级；接收端认证原 Run/operation/审批绑定，不接受调用者任意 Wait token |
| Wait 与派发顺序 | 先持久准备，Wait 可回调后才向外发送；处理迟投和提前完成。Outbox 不在 EffectInvocation 范围，Host 必须验证原 Prepared/Wait/审批绑定和当前业务权限，在受理事务中检查原 deadline，不能借用旧 prepare invocationAuthority |
| 回调入口 | 认证租户 / Run / operation，校验精确 receipt；token 受保护且只绑定原 Wait |
| 结果采用 | pending、native timeout、外部业务结果和新执行授权彼此独立；原回执获胜后不可翻转 |
| retention / revocation | 在原 Session/Turn/command 所有权闭包中保留 Prepared、receipt、Outcome、callback 关联及确切旧部署；更新依赖清理资格对 Wait、Outbox、未判明效果的计数。撤权不自动重发，原结果查询按历史 authority 校验 |
| 验收 | 同 Run 重启、ACK loss、重复冲突、错身份、期限边界、先完成后通知、两图与多业务绑定 |

本例解决的是公开原生原语的可运行异步业务组合。它没有更改同步 DurableToolExecutor 的返回类型，也不宣称任意现有 Tool 已获得自动挂起能力。
