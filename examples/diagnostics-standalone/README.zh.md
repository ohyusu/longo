# 独立诊断记录与离线重放

[English](README.md) | 简体中文

这个独立应用依赖 Longo Core 和可选的 `longo-diagnostics` 宿主适配器，版本由 Longo BOM 提供。它运行受控模型 → READ 工具 → 不符合 schema 的响应，导出不含原始载荷的诊断报告和明确包含敏感数据的本地重放文件，然后在另一个 JVM 中验证原来的两次纯归约。它不评估模型质量、不重放整个 Run、不重新授权工作，也不执行已记录的 Tool。

同版本验证程序使用内部材料编码器写入证据报告；该编码器不属于受支持的应用 API。

本示例记录 Core 循环；Managed Durable 记录、模型质量、完整的 Run/控制/目标重放及经认证的来源证明均不在范围内。

从 Longo checkout 安装当前 BOM 和 Diagnostics reactor 闭包：

```sh
./mvnw -pl :longo-bom,:longo-diagnostics -am install
```

将本示例目录复制到 Longo 仓库之外，使用已安装的 BOM、Core 和 Diagnostics 制品构建副本。采用新的副本，避免旧依赖混入：

```sh
mvn package dependency:copy-dependencies -DincludeScope=runtime -DoutputDirectory=target/lib
```

创建有序 classpath 列表，先列 `target/diagnostic-replay-consumer-1.0.0.jar`，再列 `target/lib` 中的依赖 JAR，每行一个绝对路径。所有输入必须为真实 JAR。记录与重放使用同一列表和 JDK；class 目录、原 JAR 缺失、JDK 字节改变以及未闭合的运行时身份都会拒绝敏感重放。不下载制品，也不回退到当前 Host。

在已有父目录下指定新目录。验证器将父目录解析为真实路径，以 `0700` 权限创建目录，不复用或覆盖已有输出。

```sh
python3 /absolute/checkout/scripts/verify_diagnostic_package.py \
  --java /absolute/jdk/bin/java \
  --classpath-file /absolute/runtime/classpath.txt \
  --output /absolute/existing-parent/new-evidence-directory
```

使用 JDK 17+ 和 Python 3.9+。验证器分别启动记录、重放及错误摘要 JVM，使用 `io.github.ohyusu.longo.diagnostics.OfflineReplayMain` 重放。它检查真实 Provider/Tool 入口次数、脱敏、原归约决策一致性及反例调用的拒绝，并记录执行前后精确的 JAR 哈希。它不构建仓库、不启动数据库，也不访问 Provider 网络。

`share.json` 只包含固定诊断字段与枚举分类。`sensitive.json` 包含原用户/模型/Tool 内容、schema 和不透明 Provider continuation；它是在私有目录中新建的 `0600` 文件。不能将它作为脱敏报告分享。单独的导出摘要证明字节完整性，不证明内容来自可信来源。捕获片段缺失时明确拒绝，而不是允许重跑工作。

需要本地重放的应用应显式创建 `LocalDiagnostics.recording(AgentDiagnostics.Limits.defaults())`，通过 `AgentRunnerOptions.builder().diagnostics(recording)` 传入，并使用 `LocalDiagnostics.share(recording, runId, path)` 或 `LocalDiagnostics.sensitiveReplay(recording, runId, path)` 导出原结果的 `runId`。该 Host 工厂在绑定 Runner 之前测量运行时身份。身份不可用或过大仍允许分享诊断，但拒绝敏感重放。

仅使用 Core 的 `AgentDiagnostics.recording(limits)` 不测量文件系统/classpath/JDK，不携带运行时身份。其显式重载 `recording(limits, runtimeIdentity)` 在 64 KiB 及共享记录字节预算内深拷贝 Host 提供的事实；这些事实不授予认证或授权。默认 Runner options 不记录。Host 拥有的 recorder 可由多个独立 Runner 共享。封存记录保留编码材料，直到被显式丢弃；完成时释放仅用于捕获的消息引用。不承诺时间或 JVM 致命故障的等价性。

重放检查 Provider 归约和 schema 失败。它不同于事件订阅重放，不重建传输、Tool 接纳或目标业务 authority。
