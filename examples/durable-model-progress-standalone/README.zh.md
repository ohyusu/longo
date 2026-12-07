# Durable 模型进度的独立消费示例

[English](README.md) | 简体中文

这个独立 Maven 工程仅依赖公开 `longo-durable` artifact。它用无网络、无凭据的模型演示已有 `ModelStreamEvent` 如何到达有界异步 consumer，保留原 Run/Turn/Effect，并保持最终 Provider response 不变。

这是 adapter 边界的可运行消费检查。正常应用只调用一次 `binding.withProgress(delivery)`；`DurableAgentHost` 自动拥有 scope 的打开和关闭。本示例为了脱离数据库/CF worker，在公开 adapter 边界手动打开 scope，不能作为持久运行、恢复或生产数据库验收的替代。

先保证本机 Maven 仓库中已安装本次对应版本的 Longo 和 CF artifacts。然后从本目录执行（JDK 17）：

```sh
mvn -o -B -ntp package dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
java -cp "target/classes:$(cat target/classpath.txt)" example.DurableProgressMain
```

成功会打印 `PASS: public artifact progress, original identities, final response and owned lifecycle`。class path 应只包含本示例的 target/classes 和依赖 JAR，不能偷偷追加 Longo reactor 的 target/classes 来掩盖旧产物。

应用创建一个 delivery 并可跨多个 binding 共享，关闭顺序是 Host 先、delivery 后。暂态预览可能截断或丢失；显示已提交结果后应丢弃任何后到的预览，重启仍只读已有提交事实。更多边界见 [Durable 模型暂态进度](../../integrations/compileflow/longo-durable/TRANSIENT_MODEL_PROGRESS.zh.md)。
