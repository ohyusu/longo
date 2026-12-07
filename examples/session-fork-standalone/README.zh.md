# 独立 Branch Local HTTP 消费者

[English](README.md) | 简体中文

此应用导入 Longo BOM，不继承仓库 parent。它创建消费者拥有的确定性模型、真实 Local authority 和 loopback HTTP listener，再通过真实 AgentClient 发出每个命令和观察。不要求数据库、CF runtime、外部模型凭据或测试框架。不使用 reflection 或内部 authority 访问。

同版本验证程序还使用内部 codec 比较原协议字节及导出证据。这些实现类型并非受支持应用 API。

显式 Local 配置使用 `ForkLimits(3, 4096, 4096, 4194304)`。`ForkLimits.standard()` 表达更大的跨 authority 范围，超出当前 Local 实现上限；它不是通用 runtime 默认值。

安装同版本 Longo 制品后，将此目录复制到 checkout 外，在副本中运行（按需附加 Maven settings/private repository 选项）：

```sh
mvn package dependency:build-classpath -Dmdep.outputFile=target/runtime.classpath
consumer_cp="$(cat target/runtime.classpath)"
java -cp "target/branch-local-http-consumer-1.0.0.jar:$consumer_cp" \
  branchconsumer.LocalForkConsumer evidence/main
java -cp "target/branch-local-http-consumer-1.0.0.jar:$consumer_cp" \
  branchconsumer.LocalForkReplayConsumer evidence/replay
```

两个 main 在断言失败时均以非零退出。仅在断言通过后写入原始 authority response/receipt 证据及最终 `result.json`。每次执行使用新证据目录。

`LocalForkConsumer` 验证十项 oracle：同一 key 的八个并发请求恰好接纳一个父回执/目标；源 append 保留旧 Prefix 和原 replay；不复制执行义务；目标下一次实际 provider 调用只收到选定历史；原 key 下变更 intent 冲突；当前 CREATE_SESSION 与 READ 撤权阻止新接纳且不消耗 key；实际 commit 后截断响应仍为不确定，通过原 key 核验而不自动 retry；以及非 tail ReplaceTurn 被拒绝且其 key 不存在。场景记录四次实际 provider 入口和十五次 FORK HTTP 入口。当前权限在初始 HTTP 认证和 authority 调用之间撤销，因此检查实际当前授权，而非仅初始路由权限。

截断 oracle 有意用 malformed JSON 替换已接纳 authority reply，证明丢失有效应用响应后的恢复，不证明 TCP disconnect 或进程 crash 行为。FORBIDDEN 保留 UNDISCLOSED 接纳语义；client 不得将其转换为已验证拒绝。恢复权限后才允许单独 absent-key 检查。

`LocalForkReplayConsumer` 只运行额外回归：同键披露已接纳 FORK 回执前检查当前 READ。恢复 READ 后，原回执/目标仍可获得，无新父 revision 或 provider 调用。

此 Local 示例不授予 PostgreSQL 恢复、workspace 交付、删除安全或进程 crash 恢复资格。

## 通过已安装 JAR 验证 Context lineage

第三个入口 branchconsumer.LocalContextLineageConsumer 使用相同独立 POM 及 Harness、HTTP 和 Client 依赖。在隔离 Maven repository 安装当前候选制品，将此示例复制到 checkout 外并运行：

```sh
: "${LONGO_LINEAGE_STAGE:?set the directory containing settings.xml and m2 for the installed candidate}"
mvn -B -ntp -s "$LONGO_LINEAGE_STAGE/settings.xml" \
  -Dmaven.repo.local="$LONGO_LINEAGE_STAGE/m2" \
  package dependency:build-classpath -Dmdep.outputFile=target/runtime.classpath
consumer_cp="$(cat target/runtime.classpath)"
java -cp "target/branch-local-http-consumer-1.0.0.jar:$consumer_cp" \
  branchconsumer.LocalContextLineageConsumer evidence/context-lineage
```

使用新证据目录；应用拒绝覆盖已有目录。断言或操作失败以非零退出并写 `failure.json`。失败时也保留 Provider 请求、HTTP 命令响应及累计身份 trace。全部断言通过且自有资源成功关闭后，才写入含 `passed: true` 的 `result.json`。

应用在 Local authority 上启用 Memory、Context 和有界 Fork，并通过 `AgentClient` 与真实 loopback `SessionHttpServer` 发出所有命令及观察。消费者拥有的确定性模型记录实际 provider 入口。retrieval binding 读取一份原 document，并暴露当前权限 predicate。不使用 reflection、内部 Session、仓库 parent、测试 class 或新依赖。

源在首个 Turn 运行时准备该 retrieval。第二个 Turn 通过公开 `ContextUse` 采纳精确 preparation 和 candidate；消费者验证 provider 收到 source fact，且 preparation 记录原 adopting Turn。然后保留公开 history head，提交额外 source suffix，再 fork 选定的较早 prefix。目标无继承执行义务。其首个新 provider 调用收到原派生 assistant message 身份及选定的源输入，不含后续 suffix。

随后消费者撤销原 document 权限。目标下一已接纳 Turn 必须以公开 reason `FAILED`、code `context.source-invalidated` 终止，且无进一步 provider 入口或 retrieval read。期望 code 遵循实现中的 source fence 及公开终止映射；无关失败不满足 oracle。原已接纳 Turn 回执、source preparation/adoption、source history head 和 fork 回执仍可观察。显式同键 fork replay 返回原回执；重开借用目标句柄观察保留的目标历史及 blocked Turn。

期望成功计数为 **4 次 provider 入口**（三个 source Turn 及一个 target continuation）、**1 次 retrieval read**、**2 次 FORK HTTP 入口**（原接纳及显式同键 replay）和 **9 次命令 HTTP 入口总数**。这些是确定性正确性观察，不是模型质量或延迟测量。

证据文件包括：

- `command-*.json`：原 HTTP 命令响应正文，保留完整公开回执身份。
- `http-commands.json`：命令 operation、key、响应状态及 response-file index。
- `provider-requests.json`：实际 provider 入口编号、执行/Turn 身份及精确消息身份/文本。
- `context-work.json`：最新原始公开 preparation 观察，包括原 preparation/adoption 事实。
- `blocked-turn.json`：blocked Turn 的最新原始公开观察，包括其终止 reason/code。
- `trace.json`：完整 source/target Session 及 Turn reference、preparation/fork command reference、已观察 history 坐标和计数器，包括失败时的部分进度。
- `result.json`：成功断言及计数；失败时用 `failure.json` 诊断。

这是通过 HTTP 消费的 Local authority。重开借用句柄发生于同一 owner 进程内。轨迹执行调用 `LocalContextLineage.freeze` 与 `retainedMaterials` 的 Context-enabled fork 路径；消费者仍不可访问其内部表示。不建立 Managed/PostgreSQL 行为、进程 crash 恢复、模型质量或端到端性能改善。部分可调用第一方类型（包括 `CommandRef`）仍标记 unstable；本示例不授予跨版本 API 兼容性。
