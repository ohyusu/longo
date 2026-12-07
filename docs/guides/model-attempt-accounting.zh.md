# 模型尝试计量

[English](model-attempt-accounting.md) | 简体中文

默认模型契约仍是**报告的用量**：`RunLimits.maxCost` 比较 adapter 报告的用量，不提供派发前金额保证。不从字符数或 token 估算推断 Provider 价格或费用上限。

`AccountedAgentModel` 是显式 Local/Durable profile。Host 提供不可变 `ModelAttemptPolicy`、针对精确请求的费用估计以及 `ModelAttemptStore`。`STRICT` 要求以 Host 归一化计费单位证明上限；`ESTIMATED` 允许实际超额并报告。Provider 超出已证明的严格上限时产生 `MODEL_COST_BOUND_VIOLATED`，实际用量仍保留。缺失上限时在派发前拒绝。

```java
var policy = new ModelAttemptPolicy("provider-contract-v1", ModelAttemptPolicy.CostMode.STRICT,
        true, Duration.ofSeconds(30), 2, Set.of());
var accounted = new AccountedAgentModel(rawModel, attemptStore, policy,
        exactRequest -> providerContract.upperBound(exactRequest), Clock.systemUTC());
var agent = Agent.builder().id("assistant").version("1").instructions("Answer")
        .model(accounted).build();
```

布尔值 `generationOnly` 是可信 Host attestation，不是模型提供的标志。它表示远端操作只生成数据：没有 hosted tool、业务写入或共享远端 conversation 修改。允许 Tool-call 建议；Runtime 只执行已提交 response。不要将此例外用于 hosted agent 或未知副作用。

每次物理尝试在调用 delegate 前预留费用，获得独立的 Provider 可见 occurrence，并保留精确请求绑定。超时仅关闭 response 接受窗口。`NO_USABLE_RESPONSE` 不表示 Provider 未执行或未计费。在新尝试预留前，旧 reservation 仍占用决策预算。已知失败重试需要显式 failure-code allowlist。现有 Product retry decorator 遵守 `singlePhysicalAttempt`，不能在一次 accounted attempt 内隐藏另一调用。其他 adapter 必须关闭 SDK 内部 retry；此契约不能检查任意第三方代码。

预留额度并发出预留事件后，运行时在真正请求模型前再次检查取消标记和调用截止时间。此时若负责派发的调用方停止，`cancelBeforeDispatch` 记录零用量。尚未结算的预留项转为不可重试的终态失败；若并发观察者已关闭响应接收窗口，则保留原决定。调用方可以停止等待返回的异步结果，但若要取消原调用，应使用取消标记。

Response 与窗口关闭在 attempt store 的同一原子写入点竞争。迟到文本不能执行 Tool 或替换选定 response。迟到用量按原 attempt 和 charge identity 追加。相同证据幂等；冲突 charge 可见且永不重复相加。`respond` 使用 Provider response ID 作为 charge identity，Provider 无 ID 时使用 `response`。同一计费项后续证据必须复用该身份；随机新 ID 会错误描述为另一笔费用。只有真实不同计费项才能使用不同 ID。同一项报告冲突时，view 使用最大报告金额并标记冲突；这是保守的未结算视图，不是精确账单。`usage(runId)` 是派生计费视图，永不将未知 reservation 返还给活跃决策预算或改写不可变 completion。Completion 在其接受的 assistant message 中保留 unknown usage flag 和 `runtime.accounting.*` attempt 引用；原 Provider response 在 attempt store 中保持不可变。此为每个 Run 的计量，不是跨 Run 或租户配额服务。

Local 执行使用 Host 拥有、保留有界的 `InMemoryModelAttemptStore`。对于需要跨崩溃保存计费证据的已保存 Local 产品，应使用持久 Store；内存 profile 不保证重启恢复。Durable 执行安装 `db/longo/durable` migration location；其 `V1__evidence.sql` 初始 schema 已包含 model-attempt accounting。使用 `PostgresModelAttemptStore` 并通过 `DurableModelBinding.accountedGeneration` 绑定。Worker 丢失恢复使用普通 CF 有界 retry policy，没有额外 Agent recovery worker。重试先检查原 attempt，不能重新派发已预留的身份。CF 仍是逻辑 Provider Effect 的调度与租约权威；独立物理尝试及费用事实由 Longo 拥有。

PostgreSQL 实现按 tenant 和 Run 串行化短 accounting transaction，在锁内不做外部 I/O，并以数据库时钟检查 response deadline。构造 Store 时固定租户 scope。Usage evidence 只追加，response decision 只写一次，未知 reservation 不可清除。必须按 Run 的计量义务保留这些事实；不能根据执行完成自动推断计量保留期。

Product Host 通过已有 model supplier 或返回 accounted `ProductModelHandle` 的 `ProductProviderFactory` 接受该 profile。Host telemetry 和 retry instrumentation 留在 accounting 内部，使每次真实调用都先预留费用。Product Durable 仅为显式 accounted generation-only model 选择有界恢复绑定；普通 model 保留原 manual recovery contract。所提供 accounting store 必须跨 task/deployment 重建保持稳定，应用固定 artifact identity 必须覆盖 policy/cost contract。这是应用配置点；不会静默为内置 Provider 指定可信金额上限。

Ledger 持久化原 response acceptance time。若 worker 在该提交后、Longo observation receipt 前死亡，恢复使用原 timestamp 导入已接受 response，即使已过 Run deadline，并走普通 reducer/receipt 路径。OPEN generation-only attempt 等待原窗口后才考虑另一 attempt，永不重复派发已派发身份。已知失败持久化原 error code，以及根据预留 policy 和 Provider delay hint 得出的 retry decision/not-before time。Worker 替换使用冻结 decision，包括失败提交后、预留下次 attempt 前的间隙。不可重试失败和 strict-bound rejection 也跨 pre-receipt crash gap 保留原 observed time 与分类。Accounting metadata 使用已有有界 message/response envelope；耗尽时明确拒绝为 `MODEL_ACCOUNTING_EVIDENCE_LIMIT`，保留原 Provider 证据。

Accounting 和 Harness evidence 共享显式 `ModelRequestProjection`：每条 message、ToolCall、resource、continuation、Tool-result admission fact、tool contract、option 与 final schema 均参与。List 保持顺序，map 按 key 排序，collection length 和 optional presence 均有边界编码。Tool 原始输入和 schema 字符串保持精确 UTF-16 code unit；option 数值保持精确十进制值语义，不转换为 double。Accounting 在 Harness evidence domain 外独立绑定 model/policy。修正后的域为 `cfa-model-binding-v2` 和 `compileflow-provider-request-evidence/v3`；旧域记录必须保留于原部署，不能静默视为匹配修正后的证据。部署兼容性仍由 Host 负责。

经 decorator 包装的 model 通过 `ResolvedModel` 显式绑定 generation entry 与授权 `ModelAttemptEvidence` reader，两者保留相同 model identity 和捕获的不可变 accounting policy。Generation 总是调用声明 entry，accepted-outcome import 调用声明 reader。两条路径都不会解包 tracing、authorization 或 routing decorator。兼容构造器仍在装配时识别直接 accounted adapter。对于 Product 组合，`ProductModelHandle.owned` 接受返回 `Invocation(model, attemptEvidence)` 的装配 callback：先对物理 Provider 应用提供的 Host instrumentation，再加入 accounting 和逻辑 decorator。Handle 仍是 Provider 关闭的唯一 owner；evidence 角色不会获得第二个生命周期。

身份编码同时保留包含孤立 UTF-16 surrogate 的 Java 字符串。正常 Unicode 文本保留原 UTF-8 digest；孤立 surrogate 路径使用不相交标记及精确 code unit。Agent 定义数字使用 `decimal-v2`（归一化带符号系数与 long scale），保留精确数值相等性，无 scale 溢出或指数展开。这一必要修正会改变含数字值的 definition digest。应用为历史 binding 保留原部署制品；CF 和 Longo 不增加自动版本兼容或迁移路由。
