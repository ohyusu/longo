# 独立 Local 会话应用

[English](README.md) | 简体中文

本示例使用 Longo BOM，不继承仓库父 POM。应用自行提供模型和只读工具，通过真实 Harness 运行。无需 CompileFlow 编译器或运行时、Managed 服务、JDBC、数据库、真实模型凭据或测试库。

首次开发多轮应用建议从[嵌入式两轮快速入门](https://github.com/ohyusu/longo/blob/main/examples/longo-example-harness/README.zh.md)开始，创建一个 Session，每轮等待完成后提交下一轮。本包再由独立构建的 Direct 和 HTTP 消费者执行相同公开合同；[Research 示例](https://github.com/ohyusu/longo/blob/main/examples/managed-application-standalone/README.zh.md)展示如何提供自己的 READ 业务代码。受控消费者证明其声明的协议和生命周期行为，而非首次集成成本或真实模型任务质量。

准备 JDK 17+、Maven 和 Python 3.9+。先在 Longo 仓库根目录运行 `./mvnw -B -ntp -pl :longo-bom,:longo-harness,:longo-http,:longo-client -am install` 安装配套制品和 BOM，再从仓库根目录执行验证器。输出必须是仓库之外的新目录，且其父目录已存在。使用与源码安装相同的 Maven 仓库及配置：

```sh
python3 scripts/verify_local_package.py --output /absolute/new/local-consumer \
  --maven mvn -- -s /absolute/settings.xml -Dmaven.repo.local=/absolute/private-m2
```

脚本仅将这个小消费者的源码树复制至新目录，在该处构建并生成 `runtime/`，包含其 JAR 和精确运行时依赖。永不复制仓库、JDK 或 Managed package。`direct.classpath` 排除 HTTP/client、数据库、CF 及测试制品；`http.classpath` 仅额外包含现有 HTTP/client 模块。Protocol 留在 Direct 闭包中，因为 Core 使用其严格 JSON reader 进行离线 Tool schema 校验，不是 HTTP 传输依赖。拒绝非空 JAR manifest `Class-Path` 项，包括折行项。两种入口均使用显式有序 JAR classpath，而非工作区 class 或通配符。文件指纹与实际命令/输出保留在 `evidence/`。

无需 Maven 或 checkout 即可运行生成的包：

```sh
/absolute/new/local-consumer/runtime/bin/local-direct
/absolute/new/local-consumer/runtime/bin/local-http
/absolute/new/local-consumer/runtime/bin/local-resources
/absolute/new/local-consumer/runtime/bin/local-continuous-direct
/absolute/new/local-consumer/runtime/bin/local-continuous-http
```

`local-direct` 与 `local-http` 通过公开的会话和内容接口执行同一 `SessionScenario`。这是同版本验证消费者：其回执比较、wire encoding 及证据导出也使用第一方实现类型。这些验证 helper 不属于受支持应用 API。受控 provider 暂停首个真实调用，同时另一 Session 使用同一 provider。场景覆盖八个并发同键 CREATE 和 SUBMIT 请求、intent 冲突、句柄 detach/re-attach、类型化 resource 输入及 metadata、精确已提交历史、任何 provider/tool 调用前的排队取消、close-new-work/seal、原回执 replay、固定分页和类型化输出。HTTP 入口启动 loopback `SessionHttpServer.localV1` 并使用真实 `AgentClient`，不替换 Session authority。

共享 Direct/HTTP 场景要求两个 Session、五个已接纳 Turn（三个完成、一个派发前取消、一个暂态流事件后 provider 失败）、七次实际 provider 调用和三次实际 read Tool 调用。流式文本乃至完整的流式 Tool 提案都不成为已采纳输出或派发 authority。采纳前读取的固定页在权威响应提交后仍为空；失败流不贡献 Tool 调用或已采纳输出。每个 driver 内部验证原回执字节；验证器跨 driver 比较语义结果和内容摘要，排除随机身份和时间戳。失败退出码非零，绝不转换为 skip。小场景每 500 ms 轮询，仍受声明的 fixed-cut 容量约束，不授予长 Session 观察资格。

固定分页不会为满足客户端限制而截断：完整分页超出条目上限时返回 `ReadFailure.Reason.ITEM_LIMIT`，与 `BYTE_LIMIT` 分别判定。提高相应接收上限后用原游标重读，失败的读取不会推进游标。

独立的 `local-continuous-direct` 和 `local-continuous-http` 进程执行同一持续观察场景：两个 Session、41 个已完成 Turn、82 次模型调用、41 次实际 Tool 入口，以及两个观察者的 160 次并发读取。32 个显式 snapshot 填满 owner 预算，第 33 个被拒绝而普通 Turn 读取继续。控制进展后旧 output/effect/snapshot 页保持字节完全相同，UNKNOWN 在新 cut 中变为 APPLIED。每个进程将实际固定页证据保存到 `continuous-evidence.json`。有界场景使用原 300 秒 token 生命周期，不证明无限历史保留或跨进程恢复。

`SessionHandle.close()` 是 detach 而非物理 Session 资源关闭。独立 `local-resources` 进程执行原公开 `AgentSession` owner 生命周期并观察实际自有线程，不将 handle detach 当作资源清理。本包不声称任意非协作 handler 终止、进程重启恢复、实时流式传输或 Managed 等价或生产部署资格。Owner 资源清理仍由 `HarnessAgent.close()` 负责。受控模型证明调用及协议行为，而非真实模型任务质量。

## 按名称装配 Local 能力

基本嵌入式 owner 使用 `HarnessAgent.of(definition, harness)`。按需选择命名的可选 capabilities：

```java
try (HarnessAgent owner = HarnessAgent.builder(definition, harness)
        .maxSessionUpdates(2)
        .maxSessionPauseCauses(2)
        .build()) {
    int remainingSessions = owner.remainingSessionCapacity();
    // Create typed Sessions through owner.sessionAccess().
}
```

builder 复用已有 `ChildSessionOptions`、`MemoryOptions`、`ContextOptions` 及 fork 上限。只启用被选中的能力。definition、模型、tool、child target 及显式 Host executor 仍为借用资源；owner 保留自己的 Session 身份和回执。

## Local 生命周期预算与所有权

共同 `SessionAccess.createSession(...)` 入口使用当前 Local 上限。实际 Session 应读取已接纳回执的 `effectiveProfile`，而非代入客户端默认值。

| 上限 | 当前 Local 值 | 消耗方式 |
|---|---|---|
| 每个 `HarnessAgent` owner 的 Session 数 | owner 生命周期累计 64 个 | 每个已接纳 Session 占用 owner 槽位，关闭后仍保留 |
| 每 Session 接纳 Turn 数 | 默认及上限 128；CREATE 可请求更低值 | 每个新接纳 SUBMIT，包括后来取消或失败的 Turn；精确同键 replay 返回原回执 |
| 每 Session 排队 Turn 数 | 默认 32，受所选总 Turn 上限约束；CREATE 可请求更低值 | 当前排队 Turn，与累计接纳 Turn 数分开 |
| 每次 SUBMIT 输入 | 默认及上限 262,144 字节；CREATE 可请求更低值 | 规范编码的用户输入及 metadata，而非 provider token 或 HTTP 总 wire bytes |
| 每 Session 保留输入 | 16,777,216 字节 | 累计接纳的规范输入，终态结算不重置 |

实现见 [LocalSessionAccess.creationPlan](https://github.com/ohyusu/longo/blob/main/longo-harness/src/main/java/io/github/ohyusu/longo/harness/session/LocalSessionAccess.java)、[LocalProfiles](https://github.com/ohyusu/longo/blob/main/longo-harness/src/main/java/io/github/ohyusu/longo/harness/session/LocalProfiles.java) 和 [AgentSession.submit](https://github.com/ohyusu/longo/blob/main/longo-harness/src/main/java/io/github/ohyusu/longo/harness/session/AgentSession.java)。较底层的 `HarnessAgent.openSession(int)` 入口允许保留 1–1024 个 Turn；该独立上限不提高共同 Session API 的 CREATE offer。

逐 Turn 的 `RunLimits` 独立于这些 Session 累计额度，管控该 Turn 执行。Turn 捕获原 SUBMIT 时的配置；未启用可选 Session update 时使用 `RunLimits.defaults()`。后续更新影响之后的接纳。可选 update 及 USER pause 额度也是独立选择的累计 capabilities；完成 Turn 或释放 pause cause 不回补额度。

`remainingSessionCapacity()` 是观察而非预留。关闭借用句柄只解除连接。`closeNewWork` 和 `sealCommands` 是显式 Session 控制；取消回执不证明物理停止或回滚已生效 effect。关闭 `AgentSession` 保留其回执，占用同一个 owner 槽位。关闭 `HarnessAgent` 结束该 Local authority 并关闭其拥有的 Session runner；它报告剩余容量为零，不关闭借用模型、tool 或显式 Host executor。应用经各自 owner 关闭这些资源。新 Harness owner 具有新 authority 身份，不能恢复旧 owner 的 Session 或 command key。跨进程恢复需要单独配置的 Managed runtime。

`local-resources` 消费者检查接纳前、两次接纳后、Session 关闭后及 owner 关闭后的容量，并核对原回执和实际线程所有权。上述 41-Turn 持续消费者保持在声明范围内。两者均不证明无界 Session 或通过创建另一 owner 回收旧身份的方式。

## 显式 pause 消费者

安装匹配的 API、Protocol、Core、Harness、HTTP 和 Client 制品后，仅运行 pause 场景：

```sh
python3 scripts/verify_local_package.py --pause-only --output /absolute/new/local-pause \
  --maven mvn -- -o -s /absolute/settings.xml -Dmaven.repo.local=/absolute/private-m2
/absolute/new/local-pause/runtime/bin/local-pause-direct
/absolute/new/local-pause/runtime/bin/local-pause-http
```

`PauseMain` 显式选择 `SESSION_UPDATES` 和 `TURN_PAUSE`，包含两个 update 槽及两个累计 pause cause。两种模式使用同一公开 `SessionAccess`/`SessionHandle` 场景和消费者拥有的受阻 read Tool：八个并发请求共享一个原 PAUSE 回执；两个 cause 独立门控普通进展；已接纳 Tool 结算，而剩余 cause 使下一 provider 调用仍暂停；detach 和 close-new-work 不释放该 cause；释放后恰好完成两次 provider 调用及一次 Tool 调用。终态结算后仍可恢复旧 PAUSE/RESUME 字节。HTTP 模式还在恢复旧键前撤销当前 RESUME 权限，继续前恢复权限。额外传输授权断言不纳入共享语义比较。

`--pause-only` 不重跑无关 standard、resource-owner 或持续观察场景。它仍构建相同外部 POM 和精确 JAR runtime；Direct 排除 HTTP/Client JAR。这是有界 Local 消费，不是 CF/Managed native pause 资格、跨进程重启持久化或已接纳 handler 的物理中断保证。
