# 独立 Local ACP 应用

[English](README.md) | 简体中文

将 ACP 客户端连接到独立 Local 应用。示例 Maven 工程引入 Longo BOM、ACP 适配器、Harness 和 DeepSeek。官方 ACP 0.80.0 客户端启动独立宿主 JVM，通过 stdio 交换 JSON-RPC。本地 SSE 测试服务提供模型响应，不需要模型密钥。

先在 Longo 仓库根目录运行 `./mvnw -B -ntp -Pacp -pl :longo-bom,:longo-acp,:longo-harness,:longo-deepseek -am install` 安装配套源码制品。编译使用 JDK 17+，验证需要 Maven 和 Python 3.9+；实际运行 JDK 还需支持 ACP SDK。再从仓库根目录执行下方命令，输出目录必须是仓库之外的新目录：

```sh
python3 scripts/verify_acp_application.py \
  --output /absolute/new/external/acp-consumption \
  --maven /absolute/path/to/mvn \
  --maven-repository /absolute/path/to/selected-m2 \
  --java /absolute/path/to/java
```

ACP 适配器在本示例中从源码安装；依赖图必须解析 SDK 0.80.0 与 `acp-json-jackson3`。验证器只复制示例，构建独立 JAR，记录依赖哈希，并拒绝 testkit、测试类、ACP 测试、JUnit、Jackson 2、Durable、PostgreSQL 和 Service 运行时依赖。它使用已经安装的生产制品，不启动数据库。

验证同一应用宿主下的 3 个会话、9 对原始 Turn/Run、10 次实际模型适配器请求和 2 次 READ 处理函数调用。覆盖连续历史、会话间隔离、不支持的元数据或内容在派发前拒绝、接纳后响应未确认时按原键回查、独立重复提示词、取消模型和 READ 操作、活动请求期间关闭、原输出消息 ID、容量复用及 EOF 后排空和子进程退出。分别核对模型 socket 断开与宿主操作退出事件；Future 已取消不等于实际操作已退出。

`AcpHostMain` 是有明确范围的宿主示例，不是通用服务器或权限服务。它只允许一个配置的真实工作区和一个固定的只读策略工具。模型工作线程有上限；宿主生命周期最多接纳 64 个不同 Run。停止确认与操作受理使用同一把锁：确认停止后封存原 Run，拒绝晚到的操作；若操作先获准，则等待它实际退出。封存记录保留到宿主关闭，不淘汰，容量耗尽时拒绝。每次模型调用使用独立适配器，关闭时检查其解析及截止时间执行器是否终止。释放模型响应前登记工具操作的归属，处理函数在 `finally` 记录实际退出。未启动的计划工具或适配器关闭失败保持未确认，因此关闭可能失败，不会虚报成功。宿主分别释放每个绑定的资源与共享 Harness、模型工作线程。

输出目录包含命令、日志、原模型请求正文、公开结果标识及哈希。临时凭据文件权限为 0600，不进入证据归档。`result.json.passed` 要求所有检查及本次拥有的进程清理成功；需要强制终止进程时判为失败。

不支持 Managed 执行或恢复、任意远端停止或回滚、持久协议幂等、富内容/MCP/文件系统/终端/客户端审批能力、ACP v2 或不受信任的无限对端流量。本验证不覆盖完整 Java 17 运行环境矩阵。
