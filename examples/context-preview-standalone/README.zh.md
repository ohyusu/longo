# 独立应用中的显式工具文本预览

[English](README.md) | 简体中文

本示例在 Host 的 `ToolTextPreviewProjector.of(1024, 0)` 禁用及启用时，比较相同任务、模型、工具声明和 run 预算。默认 Harness 不装配该策略。独立 POM 引入 Longo BOM，不依赖仓库 parent、testkit、Durable、数据库或 desktop。

```sh
python3 scripts/verify_context_preview.py --output /absolute/new/external/directory \
  --maven /path/to/mvn --maven-repository /path/to/local/repository \
  --java /path/to/java
```

Direct/HTTP 与 OFF/ON 的每种组合读取同一合成文档一次。真实 DeepSeek adapter 发送实际 HTTP 请求给受控 SSE peer。Peer 仅根据实际收到的 tool 文本推导回答：首尾问题必须成功，而仅依赖中间内容的问题在预览下必须返回 `MISSING_MIDDLE`。这里记录信息损失，而非线上模型质量。Peer 永不以原 document fixture 兜底回答。

应用另外通过 `SessionHandle.outputs/content` 读取原 tool output，核验完整字节及省略的中间内容，并验证撤销当前 READ 权限后，同一保留引用被拒绝。模型没有自动 `context_read` tool。原 tool 不重新执行，规范输出材料不变。

原 READ 伴随一个显式 Memory claim。后续 `withoutMemory()` Turn 仍通过预览继承该历史的 provenance。贡献派生 output 时保留原 claim；撤销使其不可用，拒绝迟到的派生贡献。下一请求省略无效派生历史，同时保留独立 USER 问题。这是新的投影专项检查，不是重复完整 Memory 资格套件。

每个实际请求，消费者保存完整有边界编码的 `ModelRequestProjection` 字节和 manifest fingerprint，peer 保存原 HTTP body。规范字节、HTTP UTF-8 字节、tool 次数及耗时是不同度量。受控 peer 不发出 usage；实际 adapter 的 usage flag 必须保持未报告。Token/费用节省为 `NOT_MEASURED`，不得从字符或字节数推断。

预期默认矩阵为 4 次独立执行、24 次 provider 请求、4 次 READ 调用和 20 个原 Turn。它以 release 17 编译；在较新 JDK 运行不证明 Java17 runtime 矩阵。Managed 持久化、自动检索、异步摘要、Memory 擦除、WRITE/UNKNOWN 压缩及线上质量改善均不属于本消费者。生产组件测试另外覆盖不支持的 message/group 形式及规范请求硬上限。

Direct/HTTP × OFF/ON 矩阵检查精确请求大小与来源证据；token 节省与真实模型质量需要独立测量。
