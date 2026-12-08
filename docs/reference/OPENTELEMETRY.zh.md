# OpenTelemetry 观察层运行契约

[English](OPENTELEMETRY.md) | 简体中文

> 状态：开发者预览。实际后端、采样策略、长期指标标签基数和 SLO 需独立部署验收。
## 1. 定位

`longo-opentelemetry` 是独立可选 adapter。它订阅公开的、可重放的
`AgentRunHandle.events()`，将领域事实派生为 trace 和 duration metric：

- API/Core 不依赖 OpenTelemetry；
- adapter 的生产依赖只有 Agent API 与 OpenTelemetry API；
- SDK、exporter、Collector、采样、资源属性和生命周期由应用拥有；
- OTel 数据是观察投影，不是 Session、审计凭证或 Effect journal；
- adapter 不参与 Agent loop，不影响执行、授权、提交或恢复语义。

这种边界遵循 OTel 对库作者的建议：库只依赖 API，应用负责 SDK。当前映射不直接
采用仍在独立演进的实验性 `gen_ai.*` 名称，避免外部 schema 反向冻结领域事件。

## 2. 最小使用

```xml
<dependency>
  <groupId>io.github.ohyusu.longo</groupId>
  <artifactId>longo-opentelemetry</artifactId>
  <version>0.1.0-alpha.1</version>
</dependency>
```

```java
var observer = new OpenTelemetryAgentObserver(openTelemetry);
var handle = runner.start(agent, request);

CompletionStage<Void> telemetry = observer.observe(handle);
AgentResult result = handle.await();
telemetry.toCompletableFuture().join();
```

`observe` 应在 `start` 后立即调用。`AgentLoopRunner` 会向较晚订阅的观察器重放保留的有界事件历史，正常记录的事件流不会因短暂订阅竞态而丢失开头。按负载配置 `AgentRunnerOptions.maxReplayEvents`（默认 10,000，范围 8–1,000,000）。事件流不完整或无效导致观察失败时，不能视为已成功采集 trace。其他运行器必须满足同一 `AgentRunHandle` 契约。

观察完成 stage 只有在收到合法终态事件且 publisher 正常结束后才完成；
schema 不支持、sequence 断裂、Run ID 不一致、重复 Run 起始或非法 Tool 终态会使观察 stage
异常完成。合法的未派发 Tool 失败不创建 duration span；已派发 Tool 的终态必须匹配原 Turn、调用 ID 与名称。
终态分类使用封闭枚举，非法值不会被复制到 trace。观察层可能已经导出此前合法的 span，
因此异常完成不意味着能够撤回已导出的遥测。

## 3. 导出模型

### 3.1 Trace

| Span | 开始事实 | 结束事实 | 说明 |
|---|---|---|---|
| `longo.run` | `run.started` | completed/failed/cancelled | 一次逻辑 Run |
| `longo.model` | `model.started` | `model.response-observed` / `model.outcome-unknown` 或 Run 终止 | 只表示已 dispatch 的 Provider 调用；observed 不表示响应已被采用或 Session 已提交 |
| `longo.tool` | `tool.started` | `tool.succeeded` / `tool.failed` / `tool.result-rejected` / `tool.outcome-unknown` | validation/policy 阶段未 dispatch 的 Tool 不伪造 duration；succeeded 不表示 Session commit |

所有普通 span event 使用固定名 `longo.event`，事件 code 放在属性中；
`model.delta`、`model.tool-call-delta` 与任意 Provider progress event 不导出，以避免
token 级遥测膨胀和内容泄漏。span 使用领域事件的显式时间，而不是重放时刻。

### 3.2 Metric

当前三个 histogram 的单位都是秒：

- `longo.run.duration`
- `longo.model.duration`
- `longo.tool.duration`

当前 adapter 不建立独立 approval span 或 approval duration。metric attribute **只允许**
`longo.outcome`；实际映射使用 `completed`、`failed`、`cancelled`、`observed`、
`succeeded`、`result_rejected`、`outcome_unknown` 与 `interrupted`，不从任意事件属性扩展标签集合。

Run/Turn/ToolCall ID、agent/model/tool name、error/reason code 都不会成为 metric 标签。
需要按名称或单次执行排障时查 trace，不在时间序列里制造无界 cardinality。

## 4. 默认隐私边界

默认允许进入 span 的内容仅包括：

- Run/Turn/ToolCall correlation ID；
- agent ID/version、model ID、tool name；
- 有限 outcome/disposition/termination 分类；
- token reported flag、token count 和 Run 聚合计数。

以下内容即使被恶意塞进 `AgentEvent.attributes` 也不会复制：

- system/user/model 文本、prompt、reasoning；
- Tool arguments、Tool result、structured JSON；
- request/session metadata、任意 Provider event attributes；
- Provider response ID、approval ID/actor/reason；
- exception class/message、runtime failure reason、attestation payload/digest；
- 未列入映射表的任意属性。

这是严格的允许列表，不是按字段名猜测的禁止列表。agent/model/tool 名称是应用配置的
可观测身份；若名称本身包含租户或个人信息，应用必须先修正命名策略。

## 5. Trace 上下文传播

`observe(handle)` 默认将订阅线程上的 `Context.current()` 作为派生 `longo.run` span 的父上下文，
也可以显式传入父上下文。观察器读取已经发生的事件，无法修改已经开始的模型或工具 span 的父节点。

在处理请求的线程上捕获父上下文，再传给观察器。即使在另一个线程订阅，也能保持与原请求的关联。

```java
Context requestContext = Context.current();
var handle = runner.start(agent, request);
var telemetry = observer.observe(handle, requestContext);
```

模型适配器和工具调用使用独立的边界线程池。应用可以在为本次请求装配的模型或工具回调中，
用 `try (var scope = requestContext.makeCurrent()) { ... }` 包住实际调用。
如果适配器还要提交异步工作，应将上下文传给实际执行该工作的线程，并在线程内关闭 scope。
复用 Agent 时应为每次运行解析对应的上下文，避免共享回调捕获某个请求的父 span。
[可执行示例](../../integrations/longo-opentelemetry/src/test/java/io/github/ohyusu/longo/opentelemetry/OpenTelemetryAgentObserverTest.java)
使用真实 Runner，同时检验模型调用、工具调用与观察器导出的 span 各自的父节点。

## 6. 版本与故障策略

- 当前映射只接受 `AgentEvent` schema v2；v2 将 Tool 终态事实拆成正交的
  `outcome` 与 `disposition`；未来 schema 必须先更新映射和回归语料；
- 未知 event code 可以保留为固定 event name 下的 code 属性，但其属性默认全丢弃；
- failure/unknown span 使用 ERROR；正常业务取消不冒充系统异常，approval 事件不会创建独立 duration span；
- 映射异常结束观察 stage，但绝不能反向伤害 Agent Run；
- publisher fatal failure 不把 exception message 记录进遥测。

## 7. 真实 Collector 门禁

OpenTelemetry 官方建议在服务旁部署 Collector，把重试、批处理、加密或敏感数据过滤等
出口职责从应用卸载；官方排障指南也建议用 `debug` exporter 确认 Collector 实际收到并
处理数据。当前门禁因此验证真正的线协议边界，而不是再写一个内存 exporter fake：

- 官方 Collector Contrib 0.157.0 binary 固定版本和 SHA-256；
- receiver 只监听 loopback OTLP/HTTP，避免测试端口暴露；
- traces 与 metrics 都经过真实 `batch` processor 和 `debug` exporter；
- Java OTLP exporter 仅为 test scope，生产 adapter 仍只有 OTel API 依赖；
- Collector 最终输出必须包含 run/model span 和对应 duration metric；
- Collector 最终输出不得出现 prompt、instruction、model output 三类唯一敏感探针。

本地运行：

```bash
export OTELCOL_BIN=/path/to/otelcol-contrib
sh scripts/run-otel-collector-conformance.sh
```

Collector workflow 下载并校验固定版本的 Linux binary，归档 Collector 日志。
配置和进程生命周期由测试脚本拥有，失败时保留
`integrations/longo-opentelemetry/target/otel-collector-conformance.log`。

该门禁验证 adapter → Java SDK exporter → OTLP/HTTP → Collector receiver → batch →
exporter 及端到端敏感信息过滤。通过结果不证明具体 backend、TLS/auth、head/tail
sampling、backend attribute limit、告警查询或长期 cardinality/SLO；这些属于部署验收范围。

参考：[Collector deployment](https://opentelemetry.io/docs/collector/)、
[Collector troubleshooting/debug exporter](https://opentelemetry.io/docs/collector/troubleshooting/)、
[Java SDK/exporter configuration](https://opentelemetry.io/docs/languages/java/configuration/)、
[OTLP exporter specification](https://opentelemetry.io/docs/specs/otel/protocol/exporter/)。
