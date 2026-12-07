# 独立 Local ACP 应用

[English](README.md) | 简体中文

独立 POM 消费公开 Longo BOM、ACP edge、Harness 与 DeepSeek adapter。官方 ACP 0.80.0 Client 启动独立 Host JVM，经 stdio 交换真实 JSON-RPC。Provider 是验证器提供的受控本地 SSE；这里度量协议/运行时行为，不度量线上模型质量。

```sh
python3 scripts/verify_acp_application.py \
  --output /absolute/new/external/acp-consumption \
  --maven /absolute/path/to/mvn \
  --maven-repository /absolute/path/to/selected-m2 \
  --java /absolute/path/to/java
```

先安装选定 parent/BOM POM 和 ACP module：edge 依赖图必须解析 SDK 0.80.0 与 `acp-json-jackson3`。验证器仅复制此示例，构建独立 JAR，记录精确依赖哈希，拒绝 testkit/testclasses/ACP test/JUnit、Jackson2、durable、PG 和 service runtime 依赖。它不安装生产制品或启动数据库。

本次 exercise 证明同一应用 owner 下 3 个 Session、9 对原 Turn/Run、10 次真实 adapter 请求及 2 个实际 READ handler。覆盖共同 Session 连续历史、跨 Session 隔离、Provider 派发前不支持的 metadata/content、已接纳但未确认响应后的原 key 回查、独立重复 prompt 调用、Provider 与 READ 取消、活动 prompt 时 close、原输出 message ID、容量复用和 EOF drain/子进程退出。Provider socket 断开与 Host operation-exit 事件独立检查；已取消的 exposed Future 不作为退出证明。

`AcpHostMain` 是显式有限 Host 示例，而非通用 server 或权限服务。仅允许一个已配置真实 workspace 及一个固定 read-policy tool。Provider worker 有界；本 Host 生命周期最多接纳 64 个不同 Run 身份。Stop confirmation 与 operation admission 在同一锁下原子 seal 原 Run：晚到 admission 在创建 worker/I/O 前拒绝，先赢得 admission 则 stop 等待实际退出。Seal 保留至 owner shutdown，不驱逐，容量耗尽 fail closed。每个 provider attempt 拥有独立真实 adapter，其 close 验证所属 parser/deadline executor 终止。Tool ownership 在释放其模型结果前登记；实际 handler exit 在 `finally` 中记录。未启动的 planned tool 或失败的 adapter close 保持未确认，因此 close 可能失败而不虚报成功。Host 将 per-binding resource 与共享 Harness/model worker 分别释放。

输出目录包含精确命令、日志、原 provider request body、公开结果身份与哈希。临时凭据为 mode-0600 文件，不进入证据归档。`result.json.passed` 要求全部检查及 owned-process cleanup 成功；需要强制终止进程的 cleanup 判为失败。

不支持：Managed 执行/恢复、任意远端 stop 或 rollback、持久协议幂等、rich/MCP/filesystem/terminal/client-approval capability、ACP v2、不可信无限 peer 流量和 Java 17 runtime-matrix 资格。
