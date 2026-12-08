# 原生异步业务操作的独立消费例证

[English](README.md) | 简体中文

本工程展示一个可恢复的异步业务操作如何使用公开 CF `Effect → Wait → Effect` 协议组合；每个原生 Run 只承载一个业务操作。它不改变 Longo 的 Agent Frame、固定流程或同步 `DurableToolExecutor` 契约，也不引入第二个执行队列或调度器。

普通业务 pending 的运行状态是原生 `WAITING`。示例不会把业务 pending 写成 `ToolResult.UNKNOWN`，也不会借 recovery reconciler 轮询正常业务进度。

## 组成与权威

| 阶段 | 原生或业务权威 | 事实 |
| --- | --- | --- |
| prepare Effect | CF 原 Run / Effect；应用业务账本 | 冻结请求、实现摘要、Tool call 身份、绝对 deadline；稳定 operationId 绑定原 Run、prepare Effect 与请求摘要 |
| 原生 Wait | CF PostgreSQL Store | Wait 与 WAIT_COMMITTED Outbox 同事务提交；成功登记前没有外部业务受理 |
| Outbox 交付 | CF publisher；示例业务端 | 原 eventId 重放；业务端按原 operationId 去重，并在实际受理时检查当前业务权限与冻结 deadline |
| 业务完成回调 | 已认证的应用集成入口 | 首先保留不可变 receipt；核对 Run、operation、请求摘要与结果摘要；Wait token 加密保存且不暴露到日志 |
| completeWait | CF Store | 使用 expectedRunId + 原 Wait token；重复相同载荷幂等，冲突拒绝，截止由 Store 取得数据库权威时间决定 |
| adopt Effect | CF 原 adoption Effect；应用业务账本 | 只采用原 receipt；重启重放既有采用事实；TIMED_OUT 不采用迟到结果 |

`OperationProtocol` 使用不可变 Java records 和带长度前缀的 SHA-256 输入编码，避免拼接分隔符歧义。编码器使用 REPORT 拒绝孤立 surrogate，输入边界同时拒绝 PostgreSQL text 无法保存的 NUL；合法 Unicode 序列保持原样，不做归一化。Wait payload 只携带 receipt digest，完整业务证据留在应用账本。每次 Effect 都校验真实 `EffectInvocation.current()` 的 Run / Effect 身份；普通应用不能通过直接调用 action 构造派发上下文。

示例的 PostgreSQL 业务账本承担一个**本地可控业务服务**：持久受理表示 accepted/pending，回调才记录业务终态正文。它不是第三方 SaaS，也不证明任何外部系统拥有幂等或准确恢复能力。生产集成必须让真实业务端接受稳定业务身份，并具备按原身份查询和保留回执的能力。本例 operationId 绑定同一原生 Run / prepare Effect，只保证该 occurrence 的重放去重；新建另一个 Run 会生成另一个 operationId。退款、发票等跨 Run 去重应另用领域业务意图键，不能把样例哈希当成跨 Run exactly-once 承诺。

`implementationDigest` 是由应用提供并冻结的声明值；本例不会自动计算或证明部署 JAR 的内容摘要。生产宿主必须将它绑定到自己的准确版本/工件解析与发布策略。

## 独立构建与验收

需要 JDK 17+、已安装的对应 CF artifacts、一个专用 PostgreSQL 数据库。此工程不继承 Longo reactor，也不把 reactor target/classes 注入 classpath。

```sh
mvn -o -B -ntp package dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
export ASYNC_EXAMPLE_JDBC_URL='jdbc:postgresql://127.0.0.1:5432/your_dedicated_database'
export ASYNC_EXAMPLE_JDBC_USER='your_database_user'
# Supply ASYNC_EXAMPLE_JDBC_PASSWORD through the protected environment.
python3 verify.py
```

`verify.py` 为本次受控验收生成一个随机 AES-256 key，并只经环境传给本次验收的十二个独立 JVM；密钥不打印。生产应用必须自行提供稳定的 `ASYNC_EXAMPLE_KEY_BASE64` 配置，并在全部历史 Wait 的恢复窗口内保留它。不要用一次随机测试 key 替代生产密钥生命周期。

独立 POM 显式启用 `maven.compiler.parameters=true`，保留 CF named Action binding 所需的方法参数名。

基础四个 JVM 分别执行 migrate、prepare、resume、boundary。prepare 在 Wait 已登记后模拟业务端受理 ACK 丢失，让原生 Outbox 再交付；随后关闭原 Engine，先记录按时完成但尚未采用的 Wait。resume 从相同 PostgreSQL facts 恢复，在数据库时间到达原 deadline 后完成回放与迟到回调对抗。另一个原 receipt 先落盘、尚未完成 native Wait 就退出原 JVM，用来验证该恢复窗口不能把 timeout 提升为完成。boundary 还将真实已提交通知延迟到原 deadline 后首次交付，确认没有首次业务派发。整个过程不会重新创建旧 Run。

### Effect 提交与 ACK 的真实进程崩溃矩阵

migrate 验证真实 PostgreSQL 双线程准备竞争：同 Run 的两个不同 Prepared 同时进入账本，唯一约束选出一个赢家；另一个必须得到领域身份拒绝，原请求、派发计数与采用事实保持不变。数据库连接、超时等失败仍使验收失败。这是账本身份合同验证，不计为 native Action invocation。

随后 `EffectCrashProbe` 为下列每一行启动一个故障 JVM，再启动一个全新恢复 JVM：

| 原 Effect | 确切退出点 | 恢复要求 |
| --- | --- | --- |
| prepare | `store.prepare` 已提交返回，Action 尚未返回 | 原生租约到期形成 UNKNOWN；冻结 RETRY 策略调度同 Effect 的第二次调用，返回原 Prepared |
| adopt | `store.adopt` 已提交返回，Action 尚未返回 | 同一原 Effect 第二次调用；返回原 Outcome，业务首次受理仍只有一次 |
| prepare | 真实 PostgreSQL `recordEffectResult` 返回 ACCEPTED，worker 尚未收到该 ACK | 原 canonical result 保持不变，prepare 调用次数为 1；使用原 Prepared 创建或恢复唯一 Wait |
| adopt | 真实 PostgreSQL `recordEffectResult` 返回 ACCEPTED，worker 尚未收到该 ACK | 原 canonical result 保持不变，adopt 调用次数为 1；完成原 Run |

故障入口调用 `Runtime.halt(71..74)`，不会执行 Engine close 或 shutdown hook。父 Python 进程核对真实退出码、子进程 PID 和唯一故障记录；恢复记录还必须绑定相同 Run/Effect 与不同 JVM PID。Store wrapper 对每个调用都先真实委托 PostgreSQL，只在目标 Run、目标元素、首个 admitted attempt 的真实 ACCEPTED 回执后退出，不制造成功回执，也不修改 CF 表。

`OperationActions` 的 package-private 观察接口默认为空实现，只供此 probe 在**实际通过原生 invocation guard 的范围内**记录 ACTION_ENTERED 与 LEDGER_COMMITTED。两者分别表示适配器入口与业务账本提交，不等同外部业务效果次数。报告同时列出原始 CF attempt evidence、canonical envelope 摘要、精确业务值摘要、lease/recovery 时间和 `EFFECT_LEASE_EXPIRED_UNKNOWN` / `EFFECT_REDISPATCH_SCHEDULED` Journal 事实。前两个窗口必须观测 attempt 1→2；后两个窗口必须保持 attempt 1 且没有再次进入对应 Action。

故障用例保持原 Worker 30 秒租约和图中 retry(3,100ms,30s) 策略；业务 deadline 在新 Run 创建前按数据库时间冻结为 180 秒预算，恢复不延长它。`maxRecoveryDuration` 从 CF 首次不确定事实起算；这里重放的是按原身份幂等的账本短 Effect，正常业务 pending 仍然是 Wait。验收不调用 operator 的 NOT_EXECUTED 决议、不伪造当前 invocation scope，也不建立恢复调度器。如果原策略预算耗尽而进入 review，测试失败，不擅自重派。

报告字段 `wait_before_restart` 在恢复 JVM 启动 CF workers 之前采样。已有 Wait 时比对 Wait、event 和 token digest 的身份。尚无 Wait 时只允许根据原 canonical Prepared 创建一个 Wait。

`ledger_adoption_replay_identity_verified` 检查直接重放业务账本时的采用身份。`effect_crash_phases` 单独记录原生 Effect 崩溃与恢复结果。

期限判断检查真实 CF `resolved_at / due_at`，不把 `Thread.sleep` 结束当作按时或超时证据。轮询只等待数据库事实出现，全部等待有上界。默认冻结 60 秒窗口；慢机器可设置 `ASYNC_EXAMPLE_DEADLINE_SECONDS` 为 20–180，重启仍复用原值。

机器可读 `summary.json` 与每阶段原始日志保存在 `target/async-evidence/<batch>/`。脚本只在四个基础进程、四个指定退出码的故障进程、四个恢复进程均符合预期，且 30 项基础检查、1 项账本并发检查、22 项原生故障检查全部出现且无重复时报告通过。原业务账本和 CF Run 保留在专用数据库中，便于检查；示例不会自动清空数据库。

### 独立 deadline 合同门禁

`Request.deadline` 在构造时调用公开的 `DurableScheduleTime.requireWaitDeadlineAt`：只接受闭区间 `1000-01-01T00:00:00Z` 至 `9999-12-31T23:59:59.499Z` 内的整毫秒 Instant。这个范围是 CF 的公共调度合同，不是 PostgreSQL 物理存储上限。拒绝发生在原生 Run 受理和 prepare 账本提交之前；合法 Instant 不替换、不归一化，v1 请求字段和摘要输入字节保持不变。

完成上面的独立构建并配置专用 PostgreSQL 数据库后，运行：

```sh
python3 verify-deadline.py
```

脚本分别启动两个 JVM。合同检查覆盖两端边界值、Epoch，以及越界、亚毫秒精度和空值输入。原生检查验证最早的合法请求超时且业务受理为零，最晚的合法请求进入 WAITING 并由原回调完成一次。非法请求在创建 Run 或写入业务账本前被拒绝。

针对两个边界值，测试同时使用 SQL epoch 和 JDBC 4.2 的 UTC 读取核对业务 deadline 与原生 Wait 的 due_at。合同与数据库阶段还会比对请求身份、编码和摘要。原始日志和 `summary.json` 位于 `target/deadline-evidence/<batch>/`。

### Callback 提交前后响应失败的受控门禁

`verify-callback-ack.py` 保留两个有判别力的窗口。每个窗口分别运行 setup、fault、recover 三个独立 JVM，共六个；setup 从数据库时间冻结原始 30 秒 deadline，完成真实 Wait 登记和一次业务受理，然后正常关闭 workers。fault JVM 的 Engine 只接受命令，不启动 workers，从而不把 callback 边界与并发 adopt 的不确定性混合。

| 窗口 | 专用测试异常抛出位置 | 跨原 deadline 后的新 JVM 重放 |
| --- | --- | --- |
| before-native | 真实 `OperationStore.complete` 已提交业务 receipt，进入 Engine 代理，但尚未调用真实 `completeWait` | 原 Wait 原本仍 ACTIVE；真实完成请求提交 TIMED_OUT 后返回 INVALID_WAIT_TOKEN；保留 receipt，但不采用其正文 |
| after-native | 真实 Engine `completeWait` 正常返回后，读取原 Wait 已持久化的 COMPLETED、resolvedAt 和 canonical result envelope，再向 callback 调用栈抛出测试异常 | 在原 Run / Wait 事实仍可查询时重放同一 canonical result；原完成时间与全部 result bytes 不变，最终采用原 receipt |

fault main 只捕获专用 `SimulatedCallbackResponseFailure`；SQL、原生错误、断言失败或资源关闭失败都使门禁失败。被测 callback 方法没有成功返回；main 随后正常释放资源并返回，父脚本确认该 JVM 实际退出后才启动恢复 JVM。全部六个 JVM 的预期退出码为 0，记录明确标注 `fault=simulated_callback_response_failure`、`forceful_process_death=false`。本门禁不强制终止进程，也不宣称注入了真实网络断连、JDBC commit 抛错或突然进程死亡；这些故障模型不能用本次受控响应异常的证据代替。

两种故障点均必须在原 deadline 前被数据库时间观察到。恢复在启动 workers 前读取原 Wait / receipt，然后等数据库权威时间达到原 deadline，再用原 receipt 重放。CF 的截止裁决基于 Store 获得原 Run / Wait 锁后采样的 `resolvedAt`，不是物理事务结束时间。completed Wait 的重放保证只覆盖原 Run 和完成事实仍可查询的保留窗口，不提供永久 callback receipt。

门禁跨 JVM 核对原 Run、Prepared、requestDigest、waitId、tokenDigest、eventId、deadline、resolvedAt 与真实 `cf_durable_wait.result_envelope`；解包实际 envelope payload 核对 receiptDigest，并比较全部 canonical bytes。错误 Run 和冲突 receipt 必须在业务账本被拒绝，原事实不变且 native 调用数为 0；这证明应用身份门槛，不冒称执行了原生 WAIT_COMPLETION_MISMATCH 分支。恢复沿原 Run 执行一次 adopt，原 prepare 不重入，业务受理始终为 1，不产生 UNKNOWN 或 Effect redispatch。

使用一个新的专用 PostgreSQL 数据库，完成本工程的独立构建后运行：

```sh
python3 verify-callback-ack.py
```

脚本为六个 JVM 生成仅经环境传递的临时测试 key。阶段日志、实际进程命令/PID/退出码及 summary 保存在 `target/callback-ack-evidence/<batch>/`。所有等待有界；父脚本超时只记录仍待核实的 PID 并停止后续阶段，不强制终止子进程。该门禁独立于原 53 项与 deadline 门禁，不运行、不重计这两套历史检查。业务端仍是本地 ledger fixture，没有真实 SaaS 副作用。

## 语义边界

- Wait 超时只说明本次观察窗口结束。它不能证明外部业务未执行、执行失败或已被取消；迟到业务 receipt 会保留，但不会覆盖 TIMED_OUT 的采用结果。
- 按时完成的 Wait 在晚恢复时仍采用原 receipt，不按恢复时间重新判断历史截止，也不刷新后续执行授权。
- Wait token 是 bearer capability。AES-GCM 保护的附加数据绑定 Run、operation、event 与 Wait 身份；真实回调入口仍须完成用户/租户认证和授权。示例只提供受信任应用方法，没有匿名 HTTP 回调。
- 原生取消是协作式取消，不自动撤销已被外部业务接受的工作。业务端的权限、取消、幂等与补偿仍属于业务 authority。
- 原生 Outbox 是至少一次交付。示例证明本地业务账本在重复交付和 ACK 丢失时只接受原操作一次，不宣称跨任意第三方系统 exactly-once。
- CF 和示例表使用独立迁移 history。业务代码不修改 CF 内部表；验收入口仅通过只读 SQL 核实原生 Wait 决策、Effect/attempt 与 Journal 事实；新增 V2 probe 表只是应用自有观察记录。
- 当前 Longo 任意同步 Tool executor **不会自动持久挂起**。要让现有 Tool 直接返回 pending，仍需同步演进 Continuation / typed native 状态、两张固定图、Host 回调入口和公共 binding，并核对 ExecutionRequirement 的版本约束；只有实际改变 Frame 字段或语义时才显式升级其 schema。详见 [异步业务组合边界](../../integrations/compileflow/longo-durable/ASYNC_BUSINESS_OPERATIONS.zh.md)。
