# Longo HTTP

[English](README.md) | 简体中文

## 统一会话协议，沿用原会话服务

`SessionHttpServer` 管理 HTTP 监听器及有大小限制的工作线程和队列。会话索引、命令回执及实际执行由原会话服务管理，不在 HTTP 层重复实现。Local 与 Managed 共用 V1 协议、严格 JSON 和传输规则；可用能力、受理方式、外部操作结果及持久性取决于原服务的实际 Profile。

`AgentClient` 是异步类型化 SessionAccess 客户端。`SessionClient` 是项目内部使用的同步结构化客户端，使用同一协议。每次调用只发送一次命令；断开连接或取消本地等待不会撤销已经受理的业务操作。

## Local 入口与生命周期

```java
try (HarnessAgent agent = HarnessAgent.of(definition, AgentHarness.builder().build());
     SessionHttpServer http = SessionHttpServer.localV1(
         agent, authenticator, "tenant", "application", 0, 4, 64)) {
    // AgentClient.open(ClientOptions.of(http.uri(), ...)) uses the original SessionAccess authority.
}
```

`localV1` 只绑定本地回环地址。关闭 HTTP 时停止监听并确认处理函数已退出，不关闭借用的 Agent，也不取消或封存会话。应用负责最终关闭 `HarnessAgent`；原会话仍可通过 Direct 接口访问。

每个 Harness owner 在生命周期内最多接纳 64 个会话；增加 HTTP 监听器不会获得另一份容量。关闭单个会话不归还已保留回执所占用的名额。构造参数分别限制普通请求的工作线程数和队列长度。

Local 会话服务首次装配 HTTP 后，终生绑定同一租户及应用。同域的多个监听器共享原创建范围、幂等回执及容量；不同域的装配在构造时被拒绝，关闭监听器不解除绑定。Local 是 PROCESS_LOCAL，不支持跨进程恢复，也不提供分布式容量或生产部署保证。

## 身份、权限与受理结果

可信宿主提供 `SessionRequestAuthenticator`，从每次请求的实际凭据解析稳定操作者、原会话所有者绑定及当前权限。tenant/application 必须与固定 Local 配置匹配。操作者的完整身份和绑定标识所有者；轮换凭据不改变身份。进入原会话服务时再次检查权限，请求正文不能授予身份或权限。

`SessionRequestAuthenticator`、`ManagementRequestAuthenticator` 及其 Principal / Permission 是公开认证接口。构造 `CommandIntentInput.IntentActor` 或 ActorKind 值只检查格式，不认证调用者或授予业务权限。

每次命令使用原 `CFA-Command-Scope`、`Idempotency-Key` 和请求内容。响应丢失时，使用原范围和键查询回执。`ABSENT_AT_READ` 只表示本次读取没有看到回执，不证明并发请求以后不会受理。HTTP 202 只表示受理；取消实际生效与否需要独立读取，不能据此认定外部工作已停止、已经回滚或业务成功。HTTP 不把 UNKNOWN 或 PARTIAL 改写为成功或没有外部操作。

请求格式、认证及权限错误使用 V1 错误结构；受理之后的投影或序列化异常仍为 UNDETERMINED。不支持浏览器环境自动携带的凭据及 CORS，拒绝 Origin、重复 JSON 字段、尾随 JSON 和超限正文。

请求正文上限 1 MiB，观察响应上限 4 MiB，材料响应上限 16 MiB；实际会话服务可以有更严格的业务上限。HTTP 认证不代替工具执行前的 `ToolAdmissionGate` 或目标业务权限。

## 控制通道与传输资源

HTTP 将不同操作分到三组独立工作线程和队列：

| 通道 | 工作线程与等待队列 | 典型操作 |
|---|---|---|
| 普通请求 | `workerThreads` / `queueCapacity` | 创建、提交、配置更新、快照、事件、输出、Effect、材料、模型进度 |
| 控制 | 2 / 8 | 取消 Turn 或 Context 工作、暂停/恢复、交互应答、子任务结算、Memory 来源撤销、停止新工作、封存命令、管理策略更新和 Release 执行撤销 |
| 恢复查询 | 2 / 8 | 创建或会话命令回执、暂停状态、Turn、Interaction、Context 或 Child 工作状态、管理策略/命令/Release 执行资格 |

独立恢复查询通道允许客户端在普通请求拥塞时查询原操作；阻塞的恢复查询也不会占用取消或审批控制线程。所有通道都通过原处理函数解码、认证、检查当前权限及命令身份。路由分类不授予权限；独立容量也不是固定响应延迟或操作已经完成的保证。

JDK HTTP 入口另有 2–4 个固定工作线程，队列上限为 min(128, queueCapacity + 16)，负责解析请求头并交接请求。路由确定后，由对应通道读取正文、鉴权、调用原服务并写入响应。队列满或关闭时直接关闭未交给处理函数的连接，不在入口线程写错误正文或排空未完成输入。未收到回执的客户端保留原范围和命令键，不能仅因断连换键重试。

JDK 在应用处理函数被调用前读取请求头，未完整收到的请求头不能按业务路由分配容量。公网部署应在实际 HTTP 入口限制连接数、请求头大小及接收时限、正文与响应传输时限。此类不修改进程全局 JDK 属性，也不能单独防护慢请求头耗尽连接。关闭 HTTP 会停止入口及全部三条通道，丢弃未执行请求，在共享五秒窗口内确认实际处理函数退出；无法确认时报告关闭失败，应用应保留仍可能被使用的资源，直到清理完成。

## 观察与当前能力

`GET /v1/session-scope` 返回原创建范围及可选 Profile。快照、Turn、输出、Effect、事件及命令查询使用 V1 路由。`SessionObservationCodec` 为 Direct 字节计量及 HTTP 响应共用的规范编码器。COMPLETE 只表示该范围内枚举完整，并不表示所有外部业务操作结果都已知。

材料根据原会话范围和摘要查找已保留的根引用，再检查当前 READ。即使两个会话有同一个所有者，另一个会话也不能仅凭摘要访问。分页 token 由原服务验证；过期或无效时不会换成新的读取位置。客户端条目或字节上限不足时，不截断结果冒充完整分页；见[客户端的分页与读取限制](../longo-client/README.zh.md)。

Interaction、Context、Memory、Child work、Fork、配置更新和暂停均取决于会话实际 Profile，HTTP 不自行增加支持能力或审批结果。

| 路由 | 所需权限 | 对应接口 |
|---|---|---|
| `POST /v1/sessions/{sessionId}/turns/{turnId}/child-work` | `SUBMIT_CHILD` | `SessionHandle.submitChild` |
| `POST /v1/sessions/{sessionId}/turns/{turnId}/child-work/settlements` | `SETTLE_CHILD_WORK` | `SessionHandle.settleChildWork` |
| `GET /v1/sessions/{sessionId}/child-work/{originalCommandId}` | `READ` | `SessionHandle.childWork` |

子任务查询使用已分配的原命令 ID，不是幂等键。每次读取继续检查当前来源权限。

## Managed 装配与验证

[Managed Service](../longo-service/README.zh.md) 将已有 PostgreSQL 会话服务和 CompileFlow 工作进程装配到 HTTP。两个 Managed 构造器接受已有端点和显式监听地址；这些构造器及 SessionEndpoint、ManagementEndpoint、LocalSessionEndpoint 是内部 Host 协作接口，不是通用应用端点扩展 SPI。

应用可以使用公开的 `SessionHttpServer.localV1` 和上述认证接口。可选管理路由需独立认证器，不继承业务权限。关闭 HTTP 不关闭借用的业务或管理资源。

```sh
./mvnw -B -ntp -pl services/longo-http -am test \
  -Dtest=SessionHttpServerTest,LocalSessionHttpV1Test,SessionHttpShutdownTest,SessionHttpRecoveryObservationIsolationTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

定向测试使用真实本地 HTTP 及确定性模型，覆盖断连后的原回执、排队/活动取消、后续任务隔离、实际 Local 工具、分页材料、凭据轮换及撤权、跨域访问拒绝、owner 容量及关闭行为。另有 `SessionHttpRecoveryObservationIsolationTest` 验证三条通道的独立容量。它们不代替远端模型、持久恢复或全部 Managed Profile 的实际部署测试。

## 模型进度预览

`GET /v1/sessions/{sessionId}/turns/{turnId}/model-progress` 使用原 Bearer 身份、CFA-Command-Scope 和完整 Turn 目标。Java 的 `SessionHandle.modelProgress(turn)`、`SessionClient.modelProgress(turn)` 与 App 协议 `turn/modelProgress` 读取同一种观察。它属于普通请求，不使用控制容量，也不提交模型调用或业务命令。

响应始终含 apiVersion "1" 及原 turnRef；只有可用时才包含 preview：

```json
{
  "apiVersion": "1",
  "turnRef": {
    "sessionRef": { "scope": "original-scope", "sessionId": "original-session" },
    "turnId": "original-turn"
  },
  "preview": {
    "observationId": "opaque-observation",
    "throughSequence": "8",
    "text": "累计展示前缀",
    "truncated": false,
    "observationClosed": false
  }
}
```

`throughSequence` 是本次观察中的十进制字符串序号，不是持久游标。`text` 是累计文本前缀，用新值替换旧值。新的 observationId 表示另一观察。最多 65,536 个 UTF-16 码元，只包含 OutputTextDelta；ProviderEvent 和未提交的 ToolCallDelta 不对外展示。truncated 表示展示不完整，observationClosed 只表示观察结束。最终结果、失败、取消和业务影响仍以原 Turn、outputs 和 effects 为准。

Managed Service 在读取缓存前后核对原 Session、Turn 及工具来源的当前披露权限。任务状态可读不等于业务衍生文本可读；撤销资源权限后响应省略 preview。原所有者或 READ 权限失败仍走原错误协议。没有预览或读取失败时，客户端清除旧前缀，继续独立显示 Turn 状态，不能用缓存绕过当前披露权限。

默认 Local Session 在确认原 Turn 权限后返回无预览。Managed 预览装配、容量、保留及关闭见[Managed Service](../longo-service/README.zh.md#默认模型进度)。
