# Longo HTTP

[English](README.md) | 简体中文

## 一个 Session 协议，借用原 authority

`SessionHttpServer` 只拥有 HTTP listener 和有界 worker，不创建会话索引、命令账本或执行循环。
Local 与 Managed 使用同一个 version-one 请求 framing、严格 JSON 和传输处理；可用能力、原键接纳、
命令回执、效果知识与持久性始终由原 Session authority 及其实际 profile 决定。

`AgentClient` 是异步 typed `SessionAccess` 消费者。`SessionClient` 是同一 V1 协议的 first-party
同步结构化消费者，不是另一套 wire。两者都只发送一次命令，不通过断连或取消本地等待撤销业务。

## Local 入口与生命周期

```java
try (HarnessAgent agent = HarnessAgent.of(definition, AgentHarness.builder().build());
     SessionHttpServer http = SessionHttpServer.localV1(
         agent, authenticator, "tenant", "application", 0, 4, 64)) {
    // AgentClient.open(ClientOptions.of(http.uri(), ...)) uses the original SessionAccess authority.
}
```

`localV1` 固定绑定 loopback。关闭 HTTP 仅停止 listener 并确认 handler 结束，不关闭借用的 agent、
取消或封存 Session。应用最终关闭 `HarnessAgent`；同一个原 Session 也可继续通过 Direct 入口访问。
进程内 Session 容量来自 Harness owner 的全生命周期上限 64，而不是每个 listener 再建立一份配额和索引。
关闭单个 Session 不归还保留回执所占的 owner slot。请求 worker 与等待队列分别由构造参数限额。

一个 Local authority 首次 HTTP 装配后终生绑定同一 tenant/application；同域可以开多个 listener，
它们共享原 creation scope、幂等回执和 owner 容量。异域装配在构造时拒绝，关闭 listener 不解除绑定。
Local 是 PROCESS_LOCAL，不承诺跨进程恢复、持久存储、分布式容量或生产资格。

## 当前身份、权限与接纳知识

受信任装配提供 `SessionRequestAuthenticator`，每次从实际凭据解析稳定 actor、原 owner binding 和当前权限。
tenant/application 必须匹配 Local 的固定配置；完整 actor 与 binding 标识 owner，凭据轮换不改变身份。
权限在进入原 authority 时再次检查；请求正文不能授予身份或权限。
`SessionRequestAuthenticator`、`ManagementRequestAuthenticator` 及其 Principal / Permission 值保留为公开认证装配合同。
原 `CommandIntentInput.IntentActor` / `ActorKind` 是精确支持的身份值；构造这些值仅验证结构，不认证调用者或授予业务权限。

所有命令保留原 `CFA-Command-Scope`、`Idempotency-Key` 和意图。响应丢失时使用原 scope/key 查询回执；
`ABSENT_AT_READ` 只描述当前读点，不证明并发请求永不接纳。202 只表示接纳，取消的应用结果须独立观察，
不能据此认定远端已停止、外部效果已撤销或业务成功。UNKNOWN 与 PARTIAL 不会被 HTTP 改写成成功或无效果。

请求 framing、认证和权限失败使用原 V1 error declaration；接纳后投影或序列化异常保持 UNDETERMINED。
不支持浏览器 ambient credential 或 CORS，拒绝 Origin、重复 JSON 字段、尾随 JSON 和超限正文。
传输正文上限为 1 MiB；观察响应上限 4 MiB，材料响应上限 16 MiB，原 authority 可以要求更小的业务限额。
HTTP 的服务入口认证不代替工具执行时的 `ToolAdmissionGate` 或业务目标权限。

## 控制通道与传输资源

构造参数 `workerThreads` / `queueCapacity` 限定普通请求的执行和排队；控制请求另有 2 个 worker、8 个排队位置。
取消、暂停/恢复、Interaction 响应、Child settlement、Memory source revocation、关闭新工作、封存命令，
以及独立管理入口的 policy 更新和 Release execution revocation 使用控制通道。两条通道仍调用同一个原 handler，
正文解码、当前身份校验、权限复查、命令键和接纳结果没有旁路。阻塞的普通 authority、未收齐的普通正文和慢观察响应
不会占用控制 worker。控制自身也有上限，不能把接纳当作已完成取消。

JDK 入口另有 2–4 个固定 worker、最多 128 个排队位置，只负责请求头解析和交换对象交接。
路由确定后，请求体、鉴权、authority 调用和响应写入都归所选通道。队列满或关闭时直接关闭尚未交给 handler 的 exchange，
不在入口线程写错误正文或排空未完成的输入，防止拒绝路径反过来占住入口。客户端没有收到命令回执时保留原 scope/key 查询，
不能把断连推定为业务未接纳，尤其不能为此前不确定的请求生成新键。

请求头在 JDK 调用应用 handler 之前读取，尚未完整的请求头不能按业务路由分配控制容量。
公网部署必须在原 HTTP 入口设置连接数、头部大小/接收时限和正文/响应传输时限；本类不在进程中改写全局 JDK 属性，
也不声称能单独隔离原始慢头连接洪泛。HTTP 关闭会停止入口与两条通道，丢弃尚未执行的排队 exchange，
并在统一五秒窗口内确认实际 handler 退出；不响应中断的 authority 仍报告关闭未确认，调用者保留资源 owner 后再完成清理。

## 观察与当前能力

`GET /v1/session-scope` 返回原 parent scope 和 profile offers；Session snapshot、Turn、outputs、effects、
events 与命令 lookup 均通过现有 V1 路由读取。`SessionObservationCodec` 为 Direct 字节计量与 HTTP
完整响应共用的 typed canonical writer。COMPLETE 仅表示该范围枚举完备，不表示业务效果全部确定。

材料以原 Session scope 和 digest 定位原保留根，再校验当前 READ；同 owner 的另一个 Session 无权仅凭 CAS digest 读取。
分页 token 由原 authority 验证，HTTP 不解码 token，也不以新读点替换过期或失效的固定页。
Interaction、Context、Memory、Child work、Fork、配置更新和暂停能力由实际 profile 决定，HTTP 不合成支持或审批结果。

| 路由 | 所需权限 | 原 typed operation |
|---|---|---|
| `POST /v1/sessions/{sessionId}/turns/{turnId}/child-work` | `SUBMIT_CHILD` | `SessionHandle.submitChild` |
| `POST /v1/sessions/{sessionId}/turns/{turnId}/child-work/settlements` | `SETTLE_CHILD_WORK` | `SessionHandle.settleChildWork` |
| `GET /v1/sessions/{sessionId}/child-work/{originalCommandId}` | `READ` | `SessionHandle.childWork` |

Child read 路径使用已分配的原 command ID，不使用幂等键。所有读取继续检查当前来源权限。

## Managed 装配与验证

两个 Managed 构造器接受已有 endpoint 和显式 listener 地址；
[Managed Service](../longo-service/README.zh.md) 注入已有 PG authority 与 CF 驱动。
这些构造器以及 `SessionEndpoint`、`ManagementEndpoint`、`LocalSessionEndpoint` 是第一方 Host 协作面，
不定义应用 endpoint 扩展 SPI。`SessionHttpServer.localV1` 和上述公开认证装配合同保持可用。
可选管理路由必须配独立 management authenticator，不继承业务权限。关闭 HTTP 不关闭借用的业务或管理资源。

```sh
./mvnw -B -ntp -pl services/longo-http -am test \
  -Dtest=SessionHttpServerTest,LocalSessionHttpV1Test,SessionHttpShutdownTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

定向测试使用真实 loopback HTTP 和确定性模型，覆盖断连后的原回执、queued/active 取消、后继隔离、
实际本地工具、固定页与材料、凭据轮换/撤权、跨域隔离、原 owner 容量和 HTTP handler 关闭。
它们不等于远程 provider、持久恢复或所有 Managed profiles 的资格验收。
## 模型进度预览

`GET /v1/sessions/{sessionId}/turns/{turnId}/model-progress` 使用原 Bearer 身份、
`CFA-Command-Scope` 和完整 Turn 目标。Java 的 `SessionHandle.modelProgress(turn)` /
`SessionClient.modelProgress(turn)` 以及 App 协议 `turn/modelProgress` 消费同一个 typed observation。
它是普通观察请求，不占用控制通道，也不提交模型调用或业务命令。

响应始终包含 `apiVersion: "1"` 和原 `turnRef`；可用时才包含 `preview`：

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

`throughSequence` 是当前观察内的十进制字符串，不是持久游标。`text` 是累计前缀，消费者用新快照替换旧值；
新的 `observationId` 表示新的模型观察。文本最多 65,536 个 UTF-16 code units，仅包含 OutputTextDelta。
ProviderEvent 和未提交的 ToolCallDelta 不进入这个公开视图。`truncated` 表示展示不完整，
`observationClosed` 只表示观察已结束；最终完成、失败、取消和效果知识仍读取原 Turn / outputs / effects。

Managed Service 在读取缓存前后复查原 Session、Turn 和工具来源的当前内容披露权限。
任务状态可读不等于业务衍生文本可读；资源撤权后返回省略 `preview` 的响应。
原 owner / READ 权限失败仍使用原错误协议。消费者收到缺席预览或读取失败时清除旧前缀，
并继续独立显示原 Turn 状态，不能把旧缓存当作后续披露授权。

默认 Local Session 完成原 Turn 权限读取后返回无预览。Managed 默认装配、容量、保留期限和关闭顺序见
[Managed Service](../longo-service/README.zh.md#默认模型进度)。
