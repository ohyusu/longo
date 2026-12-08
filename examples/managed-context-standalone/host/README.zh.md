# Managed Context 宿主与测试环境

[English](README.md) | 简体中文

这是 Managed Context HTTP 示例的应用端。应用使用公共 `ManagedApplications.prepareContext` 生成原 Release，打开原 bundle 后通过既有 trusted `RegisteredManagedExecutionHost` 绑定 Retrieval 来源，再启动实际 CF worker、PG authority 和 HTTP service。它不引用 conformance/testkit 或测试 publisher，不授予生产、模型质量或完整恢复资格。

装配使用 ManagedServiceMain 所在 JAR 的 artifact 身份，并保留与原 bundle 一致的运行依赖；不能以示例 Host 自身的 JAR 代替服务身份。

## 构建

准备 JDK 21+、Maven 和 Python 3.9+。在 Longo 仓库根目录[构建配套 CompileFlow 依赖](../../../integrations/compileflow/README.zh.md)，保持相同 Maven 仓库配置，再用 `./mvnw -B -ntp -Pcompileflow-durable -pl :longo-bom,:longo-client,:longo-service -am install` 安装匹配的客户端与服务制品。分别在本宿主目录和上级客户端目录使用各自独立 POM 构建（使用新副本或清理此前的构建输出）：

```sh
mvn -B package dependency:copy-dependencies -DoutputDirectory=target/runtime
```

每个 classpath 文件必须是一行明确、有序的绝对 JAR 路径，以当前系统路径分隔符连接；先应用 JAR，再是排序后的 `target/runtime/*.jar`。不包含源码/target/classes、通配符、testkit、JUnit 或内部测试类。运行者保存依赖 JAR 与实际安装产物的 SHA256 绑定；`OrderedRuntimeArtifacts` 仍检查实际完整 JAR 内容与原 bundle。

## 原数据与门控

`ContextApplicationFactory` 的实际 `AgentModel.generate` 通过 HTTP 发送模型原请求；`tools/context_model_peer.py` 保存收到的原始字节，检查唯一的原 SYSTEM、完整已提交消息后缀、原 USER 的顺序/身份/文本。采用 Turn 必须有一条位于 SYSTEM 后的 CONTEXT，正文含 `RETRIEVED_FACT: retention=30 days`。前两个 Turn 不允许隐式出现 CONTEXT。

原 provider 请求进入后 peer 创建 `origin-entered`，只等待原 `origin-release`；原来源 reader 实际进入后 Host 写 `source-query-1.json`、`source-entered`，只等待原 `source-release`。`probe.json` 四个计数来自实际 provider、Tool、source、ranker 入口。peer 不改这些计数，也不替 Host 生成 source 进入事实。门控未按原期限释放则失败，不自动延长预算。

本模型 peer 返回固定测试响应；这条链验证事实传递与执行合同，不声称在线大模型效果。

## 使用专用 PostgreSQL 数据库运行

`tools/run_independent.py` 不创建或停止 PostgreSQL。运行前在本机创建以 `longo_context_` 开头的专属数据库，使用与数据库同名的所有者登录，并将密码写入权限为 `0600` 的文件。程序依次执行已有显式迁移入口、prepare、首个 Host 和客户端 exercise。全部原 Turn 结算后，只向自己的首个 Host 发送 SIGTERM，确认该 PID 的资源关闭证据和进程退出；再用完全相同的 Host 配置、数据库、密钥、材料和发布包启动第二个 Host，最后由第二个 Client JVM 只读 verify。恢复阶段不重复迁移或 prepare，peer 始终为原进程。它不重试失败、不换命令键、不覆盖旧证据目录，也不会通过释放门控掩盖失败。

从本宿主目录运行下方脚本。配置只包含以下字段，所有路径使用绝对路径：

```json
{
  "schema": "example.context-independent-run/1",
  "java": "/absolute/jdk/bin/java",
  "hostClasspathFile": "/absolute/host-classpath.txt",
  "clientClasspathFile": "/absolute/client-classpath.txt",
  "jdbcUrl": "jdbc:postgresql://127.0.0.1:54321/longo_context_example",
  "jdbcUser": "longo_context_example",
  "jdbcPasswordFile": "/absolute/owned-password"
}
```

```sh
python3 tools/run_independent.py /absolute/run-config.json /absolute/new-evidence
```

程序分别使用两个 Host 的实际 `READY http://127.0.0.1:port` 原根 URI 生成客户端配置。重启后的配置只更新 `sessionBaseUri`，原 `commandPrefix`、actor、策略和凭证文件都不变；原客户端配置文件保留。`profile-template.json` 是公共 service 中 `managed-read/read-profile.value.json` 的原副本；Host 显式增加既有 Session/Turn 控制、`TURN_PUBLICATION` 与 `CONTEXT` 能力，并声明 `RETRIEVAL` 的 `lookup` 策略，原 profile 声明仍标记受控开发、生产资格未评估。

证据包括：两个 Host 的独立 PID、启动和停止日志、按 PID 记录的实际 startedAt/closedAt 标记、完整 JAR hash、原请求/响应与 peer 校验、客户端原回执/观察、来源查询及重启恢复结果。HTTP exercise、原 Host 停止、Host 重启、恢复 verify 各有独立阶段结果。停止前、停止后、重启后、verify 后、最终停止后的 probe 原字节逐一保留并比较；原 bundle、密钥、配置和客户端证据也做重启前后 hash 比对。成功还要求两个 Host 均确认关闭资源、peer 无失败、两个 Host 日志无 Turn fault、输入 hash 稳定。PG 运行者另导出原数据库 journal 并检查无 fault；不得仅凭日志缺失推断原 journal 无错误。

消费本次运行结果时，必须同时确认脚本进程退出码为 `0`，且同一新证据目录中的 `result.json` 可解析、`passed` 严格为 `true`。本运行器不输出 JUnit；终端文字或单独的结果文件不能替代退出状态与结果文件的联合判据。结果缺失、读取或写入失败均不能报告通过。

重复中断下的有界收尾覆盖脚本已登记的长驻直接子进程 `peer`、`host`、`host-restart`；每个进程共用原 30 秒正常停止截止和随后 10 秒强制退出截止，中断不会刷新期限。同步 install/prepare/exercise/verify 命令仍由 `subprocess.run` 管理；上述收尾证据不扩展为所有 JVM 或未知后代均已回收。

失败时保留原库、原 bundle、原命令和全部原件，先定位最早发生的失败。清理超时会被单独记录为不通过；不把进程强制退出等同于资源有序关闭。
