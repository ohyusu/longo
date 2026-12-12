# Durable 模型进度的独立消费示例

[English](README.md) | 简体中文

这个独立 Maven 工程仅直接依赖从源码安装的 `longo-durable` 制品。它使用无需网络和凭据的模型，演示如何将 `ModelStreamEvent` 发送给有大小限制的异步消费者，保留原 Run、Turn、Effect 标识和最终模型响应。

这是适配器接口的可运行示例。实际应用只需调用一次 `binding.withProgress(delivery)`，由 `DurableAgentHost` 自动打开并关闭进度范围。为了不启动数据库或 CompileFlow worker，本示例手动打开范围；它不能代替持久执行、恢复或生产数据库验证。

先[安装配套 CompileFlow 制品](../../integrations/compileflow/README.zh.md)，保持相同 Maven 仓库配置，从 Longo 仓库根目录执行 `./mvnw -B -ntp -Pcompileflow-durable -pl :longo-durable -am install` 安装配套 Longo Durable 制品。完整集成与运行环境要求见[Durable 集成指南](../../integrations/compileflow/longo-durable/README.zh.md)。在本地 Maven 缓存完整的情况下，用 JDK 17 从本目录执行：

```sh
mvn -o -B -ntp package dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
java -cp "target/classes:$(cat target/classpath.txt)" example.DurableProgressMain
```

成功会打印 `PASS: public artifact progress, original identities, final response and owned lifecycle`。class path 应只包含本示例的 target/classes 和依赖 JAR，不要追加 Longo 仓库各模块的 target/classes，否则可能掩盖已安装制品过期的问题。

应用创建一个进度交付器，可在多个绑定间共享；先关闭宿主，再关闭交付器。临时预览可能被截断或丢失。显示已提交结果后应丢弃迟到预览，重启后只读取已提交记录。更多边界见 [Durable 模型暂态进度](../../integrations/compileflow/longo-durable/TRANSIENT_MODEL_PROGRESS.zh.md)。
