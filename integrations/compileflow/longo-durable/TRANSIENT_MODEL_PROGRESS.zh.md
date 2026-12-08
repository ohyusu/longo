# Durable 模型进度预览

[English](TRANSIENT_MODEL_PROGRESS.md) | 简体中文

模型进度用于在 Durable Run 运行期间展示文本和工具调用预览。流式片段是临时展示数据，不是已提交的执行结果。最终响应、原始观察回执、来源选择和 CompileFlow 续接仍走持久执行路径。单个 token 不写入会话事件日志或 Outbox。

## 应用接线与生命周期

内置的 `manual`、`agentDefault`、`accountedGeneration` 绑定及项目自带的 Managed 计量执行器均转发现有 `ModelStreamEvent`。创建一个共享、有上限的投递器，再通过 `withProgress` 连接模型：

```java
try (var progress = new DurableModelProgressDelivery(batch -> displayPreview(batch))) {
    var binding = DurableModelBinding.agentDefault(agent, exactModelSha256)
            .withProgress(progress);
    // Register binding in the original DurableAgentDeployment / resolver.
    // For ManagedAccountedModels.bind(...), attach progress to the returned binding.
    try (var host = openExistingHost(binding)) {
        host.start();
        serveRequests(host);  // Read final results from the existing Session/Run API.
    }
} // Close the Host before progress; share the delivery.
```

示例中的 `openExistingHost`、`displayPreview` 和 `serveRequests` 分别代表应用已有的宿主装配、界面展示和服务入口。多个模型绑定可以共用一个投递器。先关闭 Host，再关闭自己创建的投递器；Host 不关闭借用的投递器。没有观察者或观察者断开连接，不影响执行及恢复。

`withProgress` 只改变观察方式，不替换模型、执行器或核验器，不改变语义部署摘要，也不绕过可信的 Managed 计量绑定。Java record 的相等性包含投递器对象；恢复时使用 `DurableAgentBindingIdentity` 检查部署标识，而不是比较绑定对象。

自定义三参数 `DurableModelExecutor` 只提供最终响应。如需展示进度，实现四参数重载，将提供的 sink 传给模型服务，同时仍需返回最终响应。已有 `AgentModel` 可以使用 `DurableModelExecutor.fromModel(model)`。

## 观察边界

每批事件携带原 `runId`、逻辑模型轮次 `turnId` 和 `effectId`。进程内的 `streamId` 只标识此次展示流，不是恢复位置或业务幂等键。相邻文本可以合并，但不能跨越模型或工具事件合并。计量模型的 `model.attempt-reserved` 事件及其属性保持原样。

`throughSequence` 统计本次展示流已观察的源事件，不是读取持久历史或恢复执行的游标。`observationClosed=true` 只表示观察结束，原因可能是模型正常返回、失败、超时、结果未知或缓冲区耗尽。请读取实际 Run 结果判断执行结果。

`invokeProvider` 在每次结束等待时关闭观察。超时停止预览，但不取消原模型 Future，也不丢弃原调用的用量及迟到记录。迟到回调不能重新打开观察流。读取已保存的响应或恢复回执不会产生新的 token 流。

## 背压、失败与关闭

每个投递器最多按需启动一个守护线程。

| 限制 | 上限 |
|---|---|
| 保留的展示流 | 64 个 |
| 每个流等待投递的事件 | 64 个 |
| 每个流等待投递的 UTF-16 载荷字符 | 65,536 |
| 合并后的文本片段 | 8,192 字符 |
| 正在由消费者处理的批次 | 最多一个，事件数和载荷上限相同 |

缓冲区满时关闭该展示流，报告 `truncated=true`，保留上限内已观察到的前缀，不拼接丢失部分之后的文字。展示流名额用完时，只拒绝新观察，计入 `rejectedStreams()`。观察者抛出的运行时异常被隔离，计入 `observerFailures()`。模型执行、控制和结果保存都不等待消费者。

`close()` 丢弃待投递预览、拒绝新观察并中断工作线程，不等待任意应用回调。已选中的回调可能继续完成；忽略中断的回调仍可能占用这唯一的守护线程。消费者应及时返回，把慢速界面或网络 I/O 交给自己的有界通道。

## 展示与重启

将预览文本明确标为临时内容。从原 API 收到已提交结果后，用它替换预览，忽略迟到的批次。不要执行截断的工具参数，也不要从 `observationClosed` 推断成功。

重新连接或重启时，通过原执行服务读取已提交的结果及持久事件。此处通用进度投递的工具调用及模型服务事件可能含有敏感信息，不能将它等同于只提供模型正文的公开 Managed 预览。预览流不保证重放。如果应用另存展示快照，应注明它不是执行依据，不用于恢复、计费或来源接纳。

## 独立产物消费与定向验证

[独立模型进度示例](../../../examples/durable-model-progress-standalone/README.zh.md)仅依赖公开 Maven 制品，不依赖 Testkit 或内部类。它演示如何连接模型适配器及关闭资源，不运行数据库和 CompileFlow 工作进程的完整路径。

`DurableModelProgressRuntimeTest` 覆盖实际 `invokeProvider` 路径，包括慢消费者、超时、迟到事件以及部署标识不变。`DurableModelProgressDeliveryTest` 检查两种缓冲上限、相邻文本合并、调用边界、线程及展示流上限、异常与关闭。`ManagedAccountedModelsTest` 检查预览不会改变原计量执行及证据读取绑定。
