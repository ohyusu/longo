# 独立应用中的显式 Local Memory

[English](README.md) | 简体中文

在 Local 应用中显式选择记忆声明，可使用 Java 直接调用或 Local HTTP 客户端。Maven 工程引入 Longo BOM，不依赖仓库父 POM、testkit、CompileFlow Durable、数据库或 Desktop。宿主启用来源记忆，每轮选择所需的确切声明版本。`withoutMemory()` 不添加显式召回，也不会清除所选历史的来源关系。

先从仓库根目录运行 `./mvnw -B -ntp -pl :longo-bom,:longo-harness,:longo-http,:longo-client,:longo-deepseek -am install` 安装配套制品。使用 JDK 17+、Maven 和 Python 3.9+，仍从仓库根目录执行验证器，指定仓库之外的新输出目录：

```sh
python3 scripts/verify_memory.py --output /absolute/new/external/directory \
  --maven /path/to/mvn --maven-repository /path/to/local/repository \
  --java /path/to/java
```

验证器使用已安装制品构建独立 Maven 工程，通过直接访问与 HTTP 分别运行相同场景。真实 DeepSeek 适配器连接本地 SSE 测试服务。服务核对实际请求中的完整规范声明与来源材料、原用户输入、系统指令、工具及完整的历史工具调用和结果组。所有请求都在断言前记录，包括意外重试或后续调用。

测试两个共享同一显式管理范围的会话，原命令回执的重放和回查、独立偏好及计划项目断言、实际选择及 READ 工具调用，以及带来源继承的 `P → A → NONE-with-history → B → OutputSource(B)` 路径。还检查显式纠正声明版本并提交新轮次、传递失效、拒绝迟到派生写入、独立来源保留及原输出字节保留。分别验证当前 USE、CONTRIBUTE、REVOKE 权限及不同管理范围的隔离。

分别模拟旧工具调用响应与旧最终响应：测试服务收到真实请求后暂不返回，等来源撤销回执产生，再返回原响应。原 Run 必须以 `memory.source-invalidated` 失败，不启动新工具或发布最终结果。之后显式提交选择新有效版本的轮次，必须正常完成；原失败轮次不变。撤销单独记忆的使用权限后，原 USER 消息仍可作为对话事实。此操作不擦除历史，也无法收回已经发往远端的数据。

预期完整矩阵为每 driver 19 次 provider 请求、1 次 READ call。Public consumer JSON 是支撑证据，非合成 JUnit。Fixture 按 Java release 17 编译；较新 JDK 执行不证明 Java 17 runtime matrix。每个结果只证明本次调用记录的精确源码及 runtime artifacts。Managed recovery、跨 JVM 持久化、自动 Memory 提取/晋级、向量检索、线上模型质量和穷举 lifecycle/capacity 资格不属于本消费者。

不支持通过子会话将记忆跨管理范围传播。嵌套的子记忆选择或已知父记忆依赖在子任务准入前拒绝；若异步工作线程发现目标启用了记忆，则在 child CREATE 前失败，保留已受理的父回执。不依赖记忆的普通子会话维持原契约。
