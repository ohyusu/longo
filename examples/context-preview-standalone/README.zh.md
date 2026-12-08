# 独立应用中的显式工具文本预览

[English](README.md) | 简体中文

通过本示例比较完整工具输出与有大小限制的首尾预览。启用或禁用 `ToolTextPreviewProjector.of(1024, 0)` 时，任务、模型、工具声明及运行预算保持一致。Harness 默认不启用此策略。独立 Maven 工程引入 Longo BOM，不依赖仓库父 POM、testkit、Durable、数据库或 Desktop。

先从仓库根目录运行 `./mvnw -B -ntp -pl :longo-bom,:longo-harness,:longo-http,:longo-client,:longo-deepseek -am install` 安装配套制品。使用 JDK 17+、Maven、Python 3.9+ 从仓库根目录执行验证器，输出目录必须是仓库之外的新目录：

```sh
python3 scripts/verify_context_preview.py --output /absolute/new/external/directory \
  --maven /path/to/mvn --maven-repository /path/to/local/repository \
  --java /path/to/java
```

Java 直接访问、HTTP 访问分别在关闭及开启预览时读取同一份合成文档一次。真实 DeepSeek 适配器向本地 SSE 测试服务发送 HTTP 请求。服务仅根据实际收到的工具文本回答：首尾问题必须成功，依赖中间内容的问题在预览模式下必须返回 `MISSING_MIDDLE`。这用于观察信息损失，不评估线上模型质量，测试服务不会绕过输入去读取原文档。

应用另外通过 `SessionHandle.outputs/content` 读取原工具输出，核验完整字节及省略的中间内容，并验证撤销当前 READ 权限后，同一保留引用被拒绝。模型没有自动 `context_read` tool。原 tool 不重新执行，规范输出材料不变。

原 READ 同时使用一项显式记忆声明。后续 `withoutMemory()` 轮次仍通过预览继承原历史的来源关系。派生输出保留原声明；撤销后该声明不可再用，迟到的派生贡献被拒绝。下一模型请求省略失效的派生历史，保留独立 USER 问题。本测试验证预览的来源关系，更广泛的记忆场景参见[记忆示例](../memory-standalone/README.zh.md)。

每次请求保留完整的 `ModelRequestProjection` 编码及清单指纹，测试服务保存原 HTTP 正文。规范编码字节、HTTP UTF-8 字节、工具调用次数和耗时分别统计。测试服务不报告用量，适配器的用量字段必须保持未报告。Token 与费用节省均为 `NOT_MEASURED`，不能从字符或字节数推断。

预期默认矩阵为 4 次独立执行、24 次 provider 请求、4 次 READ 调用和 20 个原 Turn。它以 release 17 编译；在较新 JDK 运行不证明 Java17 runtime 矩阵。Managed 持久化、自动检索、异步摘要、Memory 擦除、WRITE/UNKNOWN 压缩及线上质量改善均不属于本消费者。生产组件测试另外覆盖不支持的 message/group 形式及规范请求硬上限。

Direct/HTTP × OFF/ON 矩阵检查精确请求大小与来源证据；token 节省与真实模型质量需要独立测量。
