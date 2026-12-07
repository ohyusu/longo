# Durable 模型暂态进度

[English](TRANSIENT_MODEL_PROGRESS.md) | 简体中文

模型流式片段只供当次运行的展示和遥测使用。最终 Provider response、原始 observation receipt、来源选择和 CF continuation 仍通过原路径保存与恢复。本功能不写每个 token，不向 AgentEvent、Session event cursor 或 CF outbox 塞入临时片段，也不建立新的恢复状态机。

## 应用接线与生命周期

默认 `manual`、`agentDefault`、`accountedGeneration` 和第一方 Managed accounted executor 都转发已有的 `ModelStreamEvent`。应用创建一个共享的有界 delivery，然后对模型 binding 调用一次 `withProgress`：

```java
try (var progress = new DurableModelProgressDelivery(batch -> displayPreview(batch))) {
    var binding = DurableModelBinding.agentDefault(agent, exactModelSha256)
            .withProgress(progress);
    // 将 binding 放入原 DurableAgentDeployment / deployment resolver。
    // 如使用 ManagedAccountedModels.bind(...)，同样对返回值调用 withProgress(progress)。
    try (var host = openExistingHost(binding)) {
        host.start();
        serveRequests(host);  // 仍从原 Session/Run API 读取最终结果
    }
} // 先关闭 Host，再关闭 progress；不得为每个 token 或每个 Run 新建线程池
```

这里的 `openExistingHost`、`displayPreview` 和 `serveRequests` 是应用已有的装配、展示和服务入口。delivery 可被多个 binding 共享，并由创建它的应用关闭；Host 不会关闭借用的 delivery。无 consumer 或 consumer 已断开时，执行和恢复继续工作。

`withProgress` 不包装或替换 model、executor、reconciler，也不改变语义 deployment digest。它保留 Managed accounted model/evidence/executor 的原可信闭包。Java record 的结构相等性包括 delivery 配置；执行与恢复必须使用既有 `DurableAgentBindingIdentity`，不把 binding 对象的 `equals` 当作部署摘要。

自定义三参 `DurableModelExecutor` 表达只提供最终响应的 adapter；可选四参重载表达增量观察能力。需要流式的自定义 adapter 应覆盖四参重载并将 sink 原样传给 Provider。它不能用流式事件替代最终 response。通用 AgentModel adapter 可用 `DurableModelExecutor.fromModel(model)`。

## 观察边界

每个 batch 保留原 `runId`、逻辑 Provider `turnId` 和 `effectId`；进程内 `streamId` 只区分一次展示生命周期，不是业务幂等键或恢复身份。accounted model 的 `model.attempt-reserved` 事件和属性保持原样；相邻文本可合并，不跨 Provider/tool 事件合并。

`throughSequence` 只计算本次投影见到的原始事件，不能用于查询历史或从断点续执行。`observationClosed=true` 仅表示投影关闭，可能由正常返回、失败、UNKNOWN、超时或缓冲耗尽触发，绝不表示结果已经成功或提交。

`invokeProvider` 在物理 await 的所有出口关闭投影。超时关闭进度不会取消原 Provider future，不会丢弃原调用的记账或迟到事实；之后的回调不能重开投影。读取已提交响应、对账或恢复旧 receipt 时也不会伪造一段新 token 流。

## 背压、失败与关闭

每个 delivery 最多一个按需启动的 daemon worker，最多保留 64 个 stream。每个 stream 的待投递缓冲同时受 64 个事件和 65,536 个 payload UTF-16 字符约束；另外至多一个同样有界的 batch 正在 consumer 内处理。相邻文本最多合并到已有 ModelStreamEvent 的 8,192 字符片段界限。

缓冲耗尽会关闭该投影并送出 `truncated=true`，保留已观察到的有界前缀，不拼接丢失边界后的文本。delivery 的 stream 槽位满时拒绝新观察，通过 `rejectedStreams()` 计数；不会拒绝模型调用。observer 的 RuntimeException 被隔离并由 `observerFailures()` 计数。Provider、控制、最终结果保存不等待 observer，consumer 再慢也不会为每个 stream 新建线程。

`close()` 丢弃待投递进度，停止新观察并中断唯一 worker，不等待任意应用回调。已经选中的回调可能结束；不响应中断的 consumer 仍可能占用这一个 daemon worker。应用 consumer 应及时返回，并把网络/UI I/O 留在自己的有界显示通道。

## 展示与重启

客户端应明确把内容标为暂态预览。收到原 API 的已提交结果后，以该结果替换预览并忽略后到的暂态 batch。不要把部分 tool arguments 执行成工具命令，不用 `observationClosed` 推断 Run 的业务终态。

重新连接或进程重启只读取原有已提交结果和持久事件；本地 token 片段不承诺重放。若应用另存展示快照，必须标明非执行依据，不能将它投入恢复、计费或来源采用。

## 独立产物消费与定向验证

[独立 public artifact 示例](../../../examples/durable-model-progress-standalone/README.zh.md)只依赖公开的 Maven artifact，不引 testkit 或内部类；它演示模型 adapter 边界的实际 sink 连接和资源关闭，不声称经过数据库/CF worker 的端到端运行。

`DurableModelProgressRuntimeTest` 覆盖真实 `invokeProvider` 路径，验证慢 consumer 不阻塞 response、超时不取消原 future、关闭后不重开和语义部署摘要不变。`DurableModelProgressDeliveryTest` 覆盖双界、相邻合并、attempt 边界、worker/stream 上限、异常隔离与关闭回收。`ManagedAccountedModelsTest` 验证 progress 保留原可信执行/证据闭包。
