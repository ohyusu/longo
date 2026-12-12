# 异步业务操作与 Durable 工具

[English](ASYNC_BUSINESS_OPERATIONS.md) | 简体中文

## 执行边界

普通 Durable 工具通过 `DurableToolExecutor.execute(ToolInvocation, DurableEffectContext)` 返回一次终态 `ToolResult`。绑定上的 manual、retry 和 reconcile 策略决定执行发生故障后如何恢复。结果核验不是正常运行中的业务任务的状态轮询。

先明确工具承诺完成什么。如果 `enqueue_job` 只承诺持久受理，返回已受理的任务引用就是成功。如果工具承诺取得任务的最终结果，仅受理不能算成功。需要长时间等待时，可以通过 Effect、Wait、Effect 组成显式业务流程，而不是一直占用工具执行线程。

内置 Agent 流程已经支持几种特定等待。`DurableAgentContinuation.Route` 包含 STEP、PROVIDER、ADMISSION、APPROVAL、QUESTION、TOOL、FINALIZATION 和 DONE。只有 APPROVAL、QUESTION 可以携带交互字段。Frame 有明确的 schema 版本，准备时固定原 Plain 或 Managed 流程定义和部署标识。Managed 子任务收集也有自己的准备、等待和接纳步骤，使用原前台工具操作。注册式 Session 的 RESPOND 能力目前支持工具审批，不支持问答；部署时会拒绝这种 Session 的 question binding。当前没有任意工具返回待完成结果后自动挂起原 Agent 流程的通用公共接口。

不要采用以下方式：

- 正常待完成的任务返回 UNKNOWN，再借故障核验不断轮询。
- 尚未得到工具承诺的结果就返回成功文本，让模型猜测何时查询。
- 在 Effect 中睡眠轮询或无限等待 Future。
- 另建执行队列、租约及重试机制，或直接修改内部 Frame 状态绕过流程。

[CI 作业示例](../../../testing/conformance/longo-durable-conformance/CI_JOB_EXAMPLE.zh.md)是受限例外。服务能按原操作键查询和取消同一作业，且取消遵循原停止意图，所以作业仍为 `RUNNING`、最终结果尚未确认时，工具返回 `UNKNOWN`。核验预算耗尽后转人工。可回调的长任务优先使用显式 Wait。

## 独立业务 Run 示例

[独立异步业务示例](../../../examples/durable-async-operation-standalone/README.zh.md)直接使用公开的 CompileFlow 制品，演示如何提交异步业务请求、等待结果并恢复原 Run，而不在等待期间占用工作线程：

1. **准备 Effect：**校验原 Run 和 Effect，保存不可变请求并派生 `operationId`，此时不执行耗时业务。
2. **Wait：**登记原绝对截止时间及回执摘要输出。CompileFlow 原子提交 Wait 和对应通知。
3. **Outbox：**可信接收端处理 `WAIT_COMMITTED`。首次受理时检查原截止时间和当前业务权限；重复投递不能再次派发业务。
4. **回调：**先保存不可变业务回执，再从受保护的存储中取回原 Wait 凭据，使用预期 Run ID 调用 `completeWait`。相同回调可以重试，标识不符或结果冲突时拒绝。
5. **接纳 Effect：**根据已提交的 `WaitOutcome` 决定是否接纳原回执。重启不创建新请求、不延长截止时间。迟到回执仍是业务事实，但不能把 TIMED_OUT 改成完成。

这里有三个不同的事实：业务操作回执、Wait 裁决及流程接纳结果。回调保存回执和调用 `completeWait` 是两个独立事务。

如果 Wait 尚未完成，取得 Run/Wait 锁后读取的数据库时间已经到达截止时间，那么即使回执已保存，也不能把超时改成完成。如果 Wait 已经按时完成，只要原记录仍然保留，即使截止时间已过，也可以重试相同的规范化完成载荷。冲突载荷仍会被拒绝；能否继续执行取决于原 Run。`resolvedAt` 是取得锁后读取的权威时间，不是 JDBC 提交返回的时间。`completeWait` 返回 Run 状态，不代表业务结果已经被流程接纳。

完成请求未获确认时，使用原操作、回执及 Wait 凭据重试。保存回执本身不等于已经建立可靠投递队列。重试回调不应创建新 Run 或再次派发业务。

示例使用不可变 Request、Prepared、Receipt 和 Outcome 记录。摘要采用带长度前缀的严格 UTF-8 编码，拒绝非法 Unicode；PostgreSQL 业务文本还拒绝 NUL。`implementationDigest` 在示例中是固定声明，部署方需要将其绑定到真实应用制品。示例操作 ID 标识原 Run 及准备 Effect；退款、发票等业务要跨 Run 去重，应使用独立的稳定业务键。CompileFlow 管理执行、Outbox 投递及超时，业务账本只记录应用事实。

## 验收与证据边界

在专用 PostgreSQL 数据库上运行示例验证脚本。`verify.py` 使用十二个独立 JVM，检查正常执行、同 Run 并发准备、Wait 和 Outbox 恢复、重复或冲突及错误标识回调、历史按时完成后的恢复、超时及已到期请求的派发拒绝。

准备和接纳各有两个崩溃场景，共四个：

| 崩溃位置 | 预期恢复方式 |
|---|---|
| 业务账本已提交，Action 尚未返回 | 原生租约回收产生 UNKNOWN，原 RETRY 计划调度同一个 Effect 的第 2 次尝试 |
| Store 的 `recordEffectResult` 已返回 ACCEPTED，工作进程尚未收到确认 | 读取已提交的结果，保留第 1 次尝试，不再次进入 Action |

两类场景都检查原 Run、完整 Prepared/Outcome 摘要、原输入、截止时间、唯一 Wait 及单次业务受理。测试仅在实际 `EffectInvocation.current()` 范围内记录调用和提交；Store 代理先执行真实写入再注入故障。父进程核对 PID 和 `Runtime.halt` 退出码。验证器不修改 CompileFlow 表，也不将未知结果声明为未执行。原尝试、结果及日志记录与直接账本重放结果分开保存。

`wait_before_restart` 在恢复 JVM 启动工作进程之前采样，不是旧进程退出前的即时快照。它用于区分 Wait 已存在与尚未创建。恢复始终使用原 Prepared 请求。

`verify-callback-ack.py` 另行测试回调确认丢失，每个场景使用三个 JVM：准备、注入响应异常并正常关闭、恢复。两个场景均跨越原截止时间：如果只保存回执、Wait 尚未完成，则按原生超时处理；如果 Wait 已按时完成，则保留原裁决并接纳原结果。这些结果与 `verify.py` 的 53 项检查分开记录。

这里使用受控业务账本，而非真实支付、发布或 SaaS 接口。崩溃测试只覆盖指定位置的进程死亡和确认丢失，不包含数据库故障切换、磁盘损坏或一般第三方网络行为。回调测试注入受控响应异常，不是强制杀进程或 JDBC 提交确认丢失。一次执行是否通过，以实际生成的 `summary.json` 为准。
