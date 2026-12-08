# Embedded Harness quickstart

[English](README.md) | 简体中文

JDK 17；仅依赖 Harness，不需要 CLI、HTTP Service、CF、数据库或云端凭据。
这是随源码提供的示例：参与 reactor 编译和测试，不部署 Maven 制品，不纳入 BOM 或稳定 API，
也不提供独立应用发行包。下述 install 仅供本地源码运行，不授予 Central 发布资格。

```sh
./mvnw -B -ntp -pl :longo-example-harness -am install
./mvnw -q -pl :longo-example-harness exec:java
```

输出：

```text
Order A-1 is paid.
Order A-1 is paid.
scope=PROCESS_LOCAL; verification=NOT_REQUESTED; turns=2
```

## 按顺序完成两轮

完整实现是 [EmbeddedOrderAgent.java](src/main/java/io/github/ohyusu/longo/example/harness/EmbeddedOrderAgent.java)：

1. 在一个 `HarnessAgent` owner 下取得 `SessionAccess`，保留原 CREATE scope/key，创建一个 Session。
2. 保留第一轮 SUBMIT key，读取接纳回执中的 `TurnRef`；使用 `SessionReads.awaitTerminal(...)` 等待原 Turn，再用 `SessionReads.messages(...)` 读取同一个固定 cut 的消息。
3. 在同一 Session 上为第二轮输入使用新的命令键，重复观察过程。只有新逻辑输入使用新键；未确认的原命令通过原 scope/key 查询。
4. 结束观察时关闭 `SessionHandle`，结束整个 Local owner 生命周期时关闭 `HarnessAgent`；应用另行关闭自己创建的模型和其他借出资源。

同一个 Session 接纳两轮输入，每轮都执行真实本地只读 Tool。`RecordedModel` 是离线确定性模型；
此示例证明 SDK 与工具循环的接线，不是云模型质量或成本实测。生产模型通过 `AgentModel` 显式注入。
`HarnessPresets.businessReadOnly()` 在工具派发入口检查效果声明，任何非 READ_ONLY 工具都不能执行。

示例使用 `HarnessAgent.sessionAccess()` 返回的共同类型合同；远端消费者使用 `AgentClient` 实现相同的
`SessionAccess`。CREATE/SUBMIT 在发送前保留原 scope/key，接纳回执与 Turn 结果分开；未确认接纳时先查
`creationCommand`/`command`，不能换键重发。输出通过固定 cut 的 `outputs` 与 `content` 读取。

`SessionHandle.close()` 只解除当前观察句柄，不关闭会话、取消 Turn 或关闭借用的模型/工具。
`cancelTurn` 是显式业务控制，排队取消先赢时模型和工具入口均为零；`closeNewWork` 拒绝新提交，
`sealCommands` 拒绝新逻辑命令，原 key 查询与重放仍保留。最终资源关闭由 `HarnessAgent` 所有者负责。
观察缓存有界，过期或容量不足明确返回错误；查询错误不代表原命令未接纳。

## 有界观察与输出读取

`SessionReads` 适合应用或命令行线程，调用方式如下：

```java
TurnResponse observed = SessionReads.awaitTerminal(
        session, originalTurnRef, Duration.ofSeconds(10));
var messages = SessionReads.messages(session, observed, Duration.ofSeconds(10));
```

每次调用使用一个累计的单调时钟期限，不为每一页或每一次查询重新分配完整超时。
输出读取默认最多 64 页、1,000 个输出、4 MiB 声明的消息材料；可用
`SessionReads.MessageReadLimits` 明确调整。它先验证固定 cut、完整数量、重复 ID、游标环与累计字节，
然后读取消息材料，保留原 `OutputRef` 和所有消息部分；不会静默截断或把最后一句话当成业务成功。
材料字节上限不等于解码后的堆内存上限，原读取端继续认证材料和当前披露权限。

TERMINAL 只表示执行结束，verification、effects、delivery、publication 仍须分别判断。
WAITING 或 BLOCKED 不会触发自动批准、重提或解除阻塞；需要交互时，调用方显式观察并响应原 Interaction。
超时、线程中断、查询失败均不取消原 Turn、不改写原异步结果、不关闭借用句柄。
调用方可保留原 scope/key/receipt，稍后继续观察。
这是阻塞式便利函数，应在应用线程使用；`SessionHandle` 实现必须及时返回异步 stage，
并自行为返回 stage 前的同步 I/O 配置期限。

## 预算、资源和下一步

一个 Local owner 最多累计接纳 64 个 Session；此处共同 Session API 默认每个 Session 累计 128 个 Turn，
CREATE 可请求更低额度。完成或取消 Turn、关闭 Session 以及解除句柄都不回补累计额度。
每个 Turn 的 `RunLimits` 与 Session 容量分开；后续配置更新不改写已经接纳的 Turn。
准确上限、关闭语义与底层 `openSession(int)` 的区别见
[Local 生命周期与预算](../local-session-standalone/README.zh.md#local-生命周期预算与所有权)。

Local 保存的是当前进程 incarnation 的事实，不支持跨进程恢复、审批 Interaction 或动态 Release。
完成此例后，可用 [独立 Research 应用](../managed-application-standalone/README.zh.md) 编写自己的固定资料 READ 工具；
其默认 Local POM 不引入 CF、Service 或数据库。需要 HTTP 时使用
[Local v1 入口](../../services/longo-http/README.zh.md)；需要持久执行时按 Research 的显式 Managed 路径准备服务。
通用 Managed READ 作者不提供强审批 WRITE；当前强审批由 Refund / Workspace 专门运行时承接。
共同接口不代表相同持久保证，受控示例也不测量真实任务质量或首次集成成本。

## English: first two turns

This is a JDK 17+ embedded example with no CF, Managed service, database or cloud credential requirement.
Run the commands above, then follow `EmbeddedOrderAgent`: create one Session, submit the first input, observe
that exact Turn until terminal and read its output, then submit the next input with a new command key.
Keep the original scope/key before sending; an unconfirmed reply requires lookup of that command.
The deterministic model exercises the actual local Tool loop and does not measure live model quality.
`SessionReads` provides cumulative-deadline observation and fixed-cut, aggregate-bounded message reads.
A timeout never cancels the original work or mutates its future. Terminal progress, verification, effects,
delivery and publication remain separate facts. The helper blocks its caller and owns no execution authority.

`HarnessAgent` retains one process-local authority and owns its Session runners. A borrowed `SessionHandle`
only detaches when closed. Models, tools and explicit host executors remain the application's responsibility.
The owner admits at most 64 Sessions over its lifetime; this shared Session entry defaults to 128 accepted
Turns per Session and permits lower CREATE limits. Completion, cancellation and closure do not replenish
those totals. Per-Turn execution limits are frozen separately.

Continue with the [independent Research application](../managed-application-standalone/README.zh.md) for your own
READ business code and optional Managed recovery. Its default Local build has no CF or database dependency.
The Managed READ factory publishes static tools over original definition resources; strong approval WRITE
currently requires the dedicated Refund or Workspace runtime and its actual Host/target qualification.
