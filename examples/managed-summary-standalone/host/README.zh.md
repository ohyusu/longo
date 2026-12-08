# Managed Summary 宿主与测试环境

[English](README.md) | 简体中文

工厂通过 `ManagedApplications.prepareSummary` 发布不可变的 managed-model 声明。打开时保留精确的最终 executor/model/reader/store 绑定。注册的 Host 使用原严格 PostgreSQL model store 和 `SummarySettings`，不创建脱离原运行的计量 reader 或额外 workflow。

`ManagedSummaryHost` 提供 `install CONFIG`、`prepare CONFIG` 和 `serve CONFIG`。Runner 创建自己拥有的 peer 和 Host 进程；调用者提供明确专用的 PostgreSQL 数据库。创建名为 `longo_summary_<run>` 的 loopback 数据库，并使用同名 owner 连接。只读 observer 使用 `PATH` 中的 `psql`。它不会启停 PostgreSQL 或修改数据库凭据。

准备 JDK 21+、Maven 和 Python 3.9+。在 Longo 仓库根目录[构建配套 CompileFlow 依赖](../../../integrations/compileflow/README.zh.md)，保持相同 Maven 仓库配置，再用 `./mvnw -B -ntp -Pcompileflow-durable -pl :longo-bom,:longo-client,:longo-service -am install` 安装匹配的制品。之后[构建两个独立应用](../README.zh.md)。每个 classpath 文件只有一行：先写应用 JAR 的绝对路径，再写该应用 `dependencies.txt` 中解析出的依赖 JAR 路径，使用本机 classpath 分隔符连接。不要包含类目录、通配符或测试制品。从本宿主目录运行下方脚本。

运行配置使用 schema `example.summary-independent-run/1`，包含 `schema`、`java`、`hostClasspathFile`、`clientClasspathFile`、`jdbcUrl`、`jdbcUser` 和 `jdbcPasswordFile`。运行时路径必须是绝对路径。Profile 模板是明确的开发声明，不代表生产资格。

```sh
python3 tools/run_summary.py CONFIG NEW_EVIDENCE_DIRECTORY
```

精确 schema 与作用域由脚本声明。只有 Runner 以 code `0` 退出、同一新证据目录下的 `result.json` 解析后 `passed` 恰好为 `true`，且 `execution-report.xml` 解析后包含一个完整轨迹 testcase、零 failure/error 且无 skipped case，消费者才可报告本次执行通过。任何制品缺失或不可读、任一条件失败，都意味着执行未通过。单独的结果标记、JUnit 报告或控制台消息均不足以证明通过。报告写入失败使执行失败；两个文件不作为一个原子事务发布。

反复中断时，有界清理覆盖已注册的长生命周期直接子进程 `peer`、`host` 和 `host-restart`。每个子进程共享原有 30 秒优雅停止期限及随后 10 秒强制停止/reap 期限；中断不会刷新期限。同步 install/prepare/exercise/verify 命令仍由 `subprocess.run` 拥有。这些清理记录不能证明所有 JVM 或未知后代进程都已回收。

仍可写入时，Runner 在 `result.json` 保留初始失败。原请求/响应字节、回执观察、JAR 身份及两次 Host 进程关闭记录仍可获取。不得复用失败运行身份伪造成功或延长原期限。
