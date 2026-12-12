# 模型调用计费与预算控制

[English](model-attempt-accounting.md) | 简体中文

## 选择费用策略

默认情况下，`RunLimits.maxCost` 检查模型适配器报告的用量，并不保证请求发出前就能确定费用上限。Longo 也不会根据字符数或 token 估算值自行推断模型价格和费用上限。

如果需要为每次真实的模型请求单独预留费用、记录用量，请使用 `AccountedAgentModel`。宿主提供不可变的 `ModelAttemptPolicy`、针对具体请求的费用估算，以及 `ModelAttemptStore`。

- `STRICT` 要求宿主使用统一的计费单位提供可信的费用上限。无法确定上限时不发送请求；报告的费用超出上限时，以 `MODEL_COST_BOUND_VIOLATED` 结束执行，同时保留实际用量。即使本次是原本允许重试的已知失败，也不再重试。
- `ESTIMATED` 允许实际报告的费用超过估算，并记录超额情况。

```java
var policy = new ModelAttemptPolicy("provider-contract-v1", ModelAttemptPolicy.CostMode.STRICT,
        true, Duration.ofSeconds(30), 2, Set.of());
var accounted = new AccountedAgentModel(rawModel, attemptStore, policy,
        exactRequest -> providerContract.upperBound(exactRequest), Clock.systemUTC());
var agent = Agent.builder().id("assistant").version("1").instructions("Answer")
        .model(accounted).build();
```

仅当宿主能确认远端操作只生成数据，不执行托管工具、不写入业务数据、不修改共享的远端会话时，才将 `generationOnly` 设为 true。模型可以建议调用工具，但 Longo 只执行已接纳响应中的工具调用。不要将这一恢复策略用于托管 Agent 或副作用不明确的操作。

## 每次请求如何执行

调用底层模型前，Longo 先预留费用，为本次真实请求分配独立标识，并绑定具体请求内容。发出预留事件后、进入模型服务前，再次检查取消标记和调用截止时间。如果负责发送请求的一方此时停止，`cancelBeforeDispatch` 会记录零用量，将尚未结算的预留关闭为不可重试的失败。如果其他观察者已提交决定，则保留原决定。仅生成数据的调用还要在派发前按存储的权威时钟检查原响应窗口。如果恢复过程已经关闭该窗口，就不再进入模型服务。确定自己尚未派发的调用方可以为已关闭的 NO_USABLE_RESPONSE 尝试记录零用量。存储检查完成后再次检查取消及截止时间；窗口仍开启不等于已经取得派发租约。取消返回的 CompletionStage 只是停止等待；若要请求取消原调用，应使用取消标记。

超时会关闭接收响应的时间窗口。`NO_USABLE_RESPONSE` 并不意味着模型服务未执行或未计费。尚未确定费用的预留，在评估是否允许下一次请求时仍占用预算。

已知失败只有在错误码位于策略明确允许的范围内时才能重试。Product 的重试装饰器遵守 `singlePhysicalAttempt`。原生 OpenAI 适配器在自己的服务视图上禁用 SDK 重试，不修改借用的客户端。但这不足以保证整个传输链只有一次实际派发。借用的 OpenAI SDK client 或 Spring AI ChatModel 默认拒绝预留单次实际调用的请求，只有宿主核实 SDK 重试、传输重放、重定向及嵌套模型调用均已禁用后，才可调用构建器的 `singlePhysicalAttemptGuaranteed()` 声明此契约。内置 OpenAI、Zhipu、Anthropic 模型包使用受控传输并通过实际 HTTP 回放验证。该声明不证明派发后失败或取消的远端请求没有执行。

## 接纳响应与记录费用

响应到达和时间窗口关闭在存储中的同一个原子写入点竞争。迟到的响应不能替换已接纳的响应，也不能触发工具调用；迟到的用量仍可以追加到原请求记录中。

模型报告最终响应或失败时，计量包装器停止接收新的预览事件，不持有预览投递锁就保存原响应、失败或用量。已经开始的预览回调仍可能延迟返回阶段的完成，但不会拖延原证据写入，也不能把已经按时提交的响应变成迟到响应。自定义预览回调应有明确上限且不阻塞；恢复时读取原调用记录。

`respond` 使用模型服务的响应 ID 作为计费项标识；没有 ID 时使用 `response`。同一笔费用的后续报告必须复用该标识。相同证据重复提交不会产生重复费用；报告冲突时，计费视图取其中最大的报告金额并标记冲突，而不是把它们相加。这是保守的待结算记录，不是最终账单。

`usage(runId)` 根据已记录的用量生成计费视图，不会把未知费用的预留释放回正在执行的预算，也不会改写已完成的结果。已接纳的助手消息保留用量未知标记及 `runtime.accounting.*` 调用引用；原始模型响应在存储中保持不变。这里提供的是单次 Run 的计量，不是租户级配额服务。

## 存储计费记录

Local 执行使用宿主管理、保留量有上限的 `InMemoryModelAttemptStore`。如果需要在重启后保留计费记录，应选择持久化实现。

Durable 执行需要安装 `db/longo/durable` 下的数据库迁移（`V1__evidence.sql` 已包含初始计费表结构），使用 `PostgresModelAttemptStore`，并通过 `DurableModelBinding.accountedGeneration` 绑定模型。Worker 丢失后的恢复沿用 CompileFlow 的有界重试策略，先检查原调用记录，不会再次发送已预留标识的请求。CompileFlow 负责逻辑模型 Effect 的调度与租约；Longo 记录每次真实请求及费用。

PostgreSQL 存储在构造时固定租户范围，按租户和 Run 串行执行短事务，使用数据库时钟检查响应截止时间。计费锁内不做外部 I/O。用量只追加，响应决定只写一次，未知费用的预留不能清除。记录的保留期限取决于 Run 的计费义务，而不只是执行是否结束。

## Worker 崩溃后如何恢复

如果 Worker 已接纳响应，但在写入 Longo 的观察回执前崩溃，恢复时通过正常的状态归约和回执流程导入原响应，保留原接纳时间，即使 Run 已超过截止时间也是如此。

如果一个仅生成数据的调用仍处于 OPEN 状态，必须等原接收窗口结束，才能考虑是否发送新请求；不能再次发送原先已派发的标识。对于已知失败，恢复使用已经保存的错误码、重试决定和最早重试时间（包括模型服务建议的等待时间）。即使崩溃发生在失败提交之后、下一次预留之前，也不会在 Worker 更换后重新计算决定。不可重试的失败和严格费用上限违规同样保留原时间和分类。如果有大小限制的消息或响应元数据无法容纳计费证据，以 `MODEL_ACCOUNTING_EVIDENCE_LIMIT` 拒绝，并保留模型服务的原始证据。

## 接入 Product 和模型装饰器

Product Host 通过模型供应接口，或返回已启用计费的 `ProductModelHandle` 的 `ProductProviderFactory` 接入模型。被包装的模型只采集每次派发的遥测信息，并遵守单次派发约束。计费层决定是否重新预留费用并重试，确保每个实际请求都有独立的预留。Product Durable 仅为明确启用计费且只生成数据的模型选择有界恢复方式；普通模型保留人工恢复契约。任务和部署重新构造后仍须使用同一计费存储，固定的应用制品标识应涵盖策略和费用契约。内置模型服务不会被默认为具备可信费用上限。

`ResolvedModel` 明确绑定装饰后的模型生成入口和获准读取 `ModelAttemptEvidence` 的接口，两者使用相同的模型标识和不可变策略。生成走声明的入口，恢复走声明的读取接口，不绕过追踪、授权或路由装饰器。兼容构造器在装配时识别直接启用计费的适配器。使用 `ProductModelHandle.owned` 时，装配回调返回 `Invocation(model, attemptEvidence)`，先将宿主的观测逻辑应用于底层模型服务，再加上计费及逻辑装饰器。只有 Handle 负责关闭模型服务；证据读取接口没有独立的生命周期。

## 请求标识与部署兼容性

计费和 Harness 共用 `ModelRequestProjection`，覆盖消息、工具调用、资源、续接内容、工具结果接纳事实、工具契约、选项及最终输出 schema。列表顺序、排序后的 Map 键、集合长度、可选字段是否存在均参与标识计算。工具原始输入和 schema 保留精确 UTF-16 码元；数值使用精确的十进制值，不转换为 double。

计费独立于 Harness 证据绑定模型和策略。计费在声明执行作用域时使用 `cfa-model-binding-v3`，否则仍使用 `cfa-model-binding-v2`。Harness 请求证据使用 `compileflow-provider-request-evidence/v3`。任一续接数据含路由指纹时，共用请求投影使用 `compileflow-model-request/v2`，否则保留 `compileflow-model-request/v1`。正常 Unicode 文本保留原 UTF-8 摘要；包含孤立代理码元的字符串使用不同的标记和精确码元。Agent 定义中的数值使用 `decimal-v2`，即归一化的带符号系数和 long 类型的 scale，避免 scale 溢出或展开指数。修正后的编码会改变包含数值的定义摘要。旧证据必须随原部署制品保留，不能视为与新标识域匹配。部署兼容性由宿主负责；CompileFlow 和 Longo 都不会自动迁移历史绑定。

## 执行作用域

逻辑模型 ID 标识定义中的模型绑定，并不证明两个客户端使用同一端点或传输配置。适配器可通过 `AgentModel.executionScope()` 提供不可变、非秘密的 SHA-256 执行标识。计量记录、独立证据读取器、冻结的 Harness Step 和 Durable 绑定均保留该标识。即使 Run、Turn、逻辑模型 ID 和请求完全相同，作用域变化也不能接纳原实际调用结果。装饰器必须原样传递作用域。

未声明作用域的应用模型仍使用原请求标识，由宿主通过模型 ID 和部署契约区分不兼容绑定。内置原生及桥接适配器提供作用域；借用的 OpenAI 或 Spring AI 模型在没有可信路由时仅限当前实例，重建实例不能证明旧调用归属。需要跨实例精确恢复时，请显式提供可信的非秘密路由标识。不要根据 API key 生成路由或执行作用域。端点一致不等于账户或租户一致。Managed Release 和 binding 契约还分别保留声明的端点、账户及凭据槽标识。新作用域不能将旧的无作用域调用证据自动归为己有。

Spring AI 可以在同一已声明路由上恢复私有工具轮。重建借用的 `ChatModel` 后如需读取原记账结果，还要通过 `SpringAiModel.Builder.executionSettings` 标识宿主拥有的配置，包括供应商专用默认参数、传输设置、自定义参数工厂和失败分类器。使用稳定的非秘密标识；缺少任一声明时，记账仅限当前适配器实例。桥接层还会绑定调用模式、单次实际派发声明及模型能力。提供可信路由和配置标识后，默认参数工厂保存可移植默认值的快照，并将 model、temperature、maxTokens、topP、topK、frequencyPenalty、presencePenalty 和 stopSequences 纳入作用域。这不等于自动检查 SDK 或自定义工厂：绑定期间必须保持声明的配置不变，配置行为改变时也要更新标识。Anthropic 和智谱产品适配器会声明 SDK 超时。对于旧版 Spring AI 作用域产生的证据，请保留当时的适配器版本。
