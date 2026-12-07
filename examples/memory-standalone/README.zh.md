# 独立应用中的显式 Local Memory

[English](README.md) | 简体中文

本应用直接及经 Local HTTP Client 消费公开 Session API。POM 引入 Longo BOM，无仓库 parent、testkit、CF Durable、数据库或 product desktop 依赖。Source Memory 由 Host 启用；每个 Turn 选择精确所需 claim version。`withoutMemory()` 不添加显式召回，也不清除选定 conversation history 的 provenance。

```sh
python3 scripts/verify_memory.py --output /absolute/new/external/directory \
  --maven /path/to/mvn --maven-repository /path/to/local/repository \
  --java /path/to/java
```

验证器使用已安装 artifacts 打包此独立 POM，然后通过 Direct 和 HTTP 运行相同场景。真实 DeepSeek adapter 连接有界本地 SSE peer。Peer 检查实际请求中的完整规范 claim 与 source material、原用户输入、系统指令、tools 及完整既有 tool-call/result group。每次请求尝试在任何断言前记录，包括非预期 retry 或 continuation。

场景验证共享同一显式 owner scope 的两个 Session；原 command receipt replay/read-back；独立 preference 和 planned-project 断言；实际 selection 与 READ tool；带继承 provenance 的 `P → A → NONE-with-history → B → OutputSource(B)`；显式纠正的 claim revision 及新 Turn；传递失效、迟到派生写入拒绝、独立 source 存续及原输出字节保留。当前 USE、CONTRIBUTE、REVOKE 权限以及其他 owner 隔离分别验证。

对于旧 tool-call response 和旧 final response 各自，peer 先收到实际请求，保留 response 并等待原 source-revocation receipt，随后返回该原 response。原 Run 必须以 `memory.source-invalidated` 失败，无新 tool invocation 或公开 final output。同一 Session 随后收到显式提交、选择新有效 revision 的新 Turn 并必须完成；旧失败 Turn 保持失败。即使单独 Memory 使用被撤销，原 USER message 仍可作为 conversation fact 使用。这不是擦除历史或召回已发送至远端的字节。

预期完整矩阵为每 driver 19 次 provider 请求、1 次 READ call。Public consumer JSON 是支撑证据，非合成 JUnit。Fixture 按 Java release 17 编译；较新 JDK 执行不证明 Java 17 runtime matrix。每个结果只证明本次调用记录的精确源码及 runtime artifacts。Managed recovery、跨 JVM 持久化、自动 Memory 提取/晋级、向量检索、线上模型质量和穷举 lifecycle/capacity 资格不属于本消费者。

此包不支持经子 Session 跨 owner 的 Memory 传播。嵌套子 Memory selection 和已知父 Memory dependency 在 child-work admission 前拒绝；异步 worker 发现启用 Memory 的 target 时在 child CREATE 前失败，同时保留已接纳父 receipt。无 Memory dependency 的普通子 Session 保持既有契约。
