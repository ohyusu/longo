# Managed 二进制部署切换

[English](README.md) | 简体中文

`scripts/verify_managed_binary_cutover.py` 通过两份冻结 Research HTTP distribution 各自的原有序 JAR classpath 消费它们。使用现有公开 Session 与 Management client、原 pause consumer 及受控 provider。不构建或替换生产制品。

提供每个 runtime 目录及其原 `evidence/runtime-before.json` manifest、带 `javac` 的 JDK、PostgreSQL 二进制、空闲 loopback 端口和此前不存在的输出目录：

```sh
python3 scripts/verify_managed_binary_cutover.py \
  --runtime-a "$LONGO_BINARY_RUNTIME_A" --manifest-a "$LONGO_BINARY_MANIFEST_A" \
  --runtime-b "$LONGO_BINARY_RUNTIME_B" --manifest-b "$LONGO_BINARY_MANIFEST_B" \
  --java "$LONGO_BINARY_JAVA" --postgres-bin "$LONGO_BINARY_POSTGRES_BIN" \
  --port "$LONGO_BINARY_POSTGRES_PORT" --output "$LONGO_BINARY_NEW_OUTPUT"
```

runner 在启动新的私有 PostgreSQL cluster 前，检查每个 manifest 中的全部 41 个 service JAR、真实生产 class 差异、相同持久 Profile/SQL resource 及四个相同的公开 client 依赖。它只停止自己的 cluster。不修改原 distribution 及已有数据库。私有输出保留生成的凭据和数据库文件；只发布经审查的证据，永不发布私有目录。

默认 `--mode held` 场景：

1. 原 A Release 在 A 下加载。B 拒绝该精确 Release，因为其已安装 classpath 不同。源码启动器探针不向任一生产 classpath 添加 helper JAR；A 的正例检查这一点。
2. A 创建其原 Session/Run，采纳两个 native hold，再停止。
3. B 在同一 authority 上启动，通过公开 revision/key 合同将新接纳切到 B，完成新 B 任务。held A 事实及派发计数保持不变。
4. 精确 A 重启并完成其原 Run。公开 CAS 将新接纳恢复到 A。replay 原晋级 key 返回原回执，不改变当前策略。
5. 默认仅 CREATE 操作证明新接纳现在选择 A 及回滚策略。不提交第三个 Run。最终计数为三个 Session、两个已完成 Run、六次受控 provider 调用。

SQL 检查将公开回执与原 Session/Turn/Run、release、registration、requirement、profile、binding、创建策略及命令 intent 字节 join。执行后检查 source/JAR hash 及进程清理。

要验证旧 requirement 可运行时的路由，在相同命令中加 `--mode unheld-routing`，并用新输出目录。A 停止后，独立源码启动的 helper 通过现有 native hold provider 释放两个原 cause。它检查原 authority、requirement、保存的公开回执、cause 来源和 native request/result replay。这是显式 native operator 操作，不是 Longo RESUME；原 PAUSE 回执仍保留。不添加 engine 或生产 classpath，SQL 观察不执行写入。

该模式要求 A 为 RUNNABLE、ACTIVE、到期且未租赁，具有 continuation 且无剩余 hold、wait、unfinished effect 或 review。B 必须完成自己的任务，而 A 完整 Run row、continuation、journal、effects 及 attempts 均不变。这些持久检查可检测成功 claim 后 release；不声称不存在 SELECT、失败或已回滚 claim attempt。随后精确 A 通过只读公开消费者完成原 Run，检查原 CREATE、SUBMIT、PAUSE 回执且不发送 RESUME。原接纳回滚及仅 CREATE 检查仍执行。

使用 `--mode mixed-overlap` 检查通过两个显式 HTTP 端点的并发执行。它阻塞各版本第二次模型响应，在一个 SQL statement 中观察两次已开始的 native Provider attempt，将 effect lease 绑定到两个自有 Java PID。当前 oracle 固定 A/B 输入中经审查的 worker identity class 字节；其他编码需独立审查。内部 PID 格式并非公开身份合同。

A 完成时 B 保留其原 pending attempt；随后 B 完成而 A service 仍存活。正常 lease heartbeat 仅可修改允许的 lease deadline/update 字段。必须匹配两个原回执、每 Run 五次外部 attempt（三次模型、两次 tool）及共六次 Provider 请求。此模式不用 native hold 或 Longo PAUSE/RESUME，创建两个 Session/两个 Run，不重复其他模式已覆盖的独立接纳回滚场景。

所有模式均为 PREVIEW 受控场景。Held/unheld 切换不授予同时 worker 资格。mixed 模式仅覆盖本次运行所用精确普通 READ Host、固定 A/B 字节和兼容 Profile/codec。不授予 `createReviewed`、LIVE、任意 replica 共享 ingress 接纳、HA、生产滚动升级、native WAIT、crash/UNKNOWN 恢复、跨二进制执行旧 Release 或模型质量资格。既有强资格入口仍保留对 mixed/unknown worker 的限制。
