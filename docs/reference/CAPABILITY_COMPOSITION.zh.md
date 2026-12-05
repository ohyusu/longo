# Longo 当前能力组合与事实边界

本页定义 Developer Preview 的能力组合与运行边界。

## 1. 定位与分层

CF 是独立、通用的 Process / Effect / Wait / Timer 执行内核，拥有原执行、结果接纳、租约与 fencing、恢复和终止的事实。Longo 负责模型循环、工具提议与批准、Session / Turn、上下文和子任务采用。Host 负责物理资源绑定、资格、权限、传输及生命周期；Code 是使用这些能力的产品。

Local 接入无需 CF。Managed 通过 Longo–CF 适配使用通用内核。某个 Agent 功能有接入缺口，应先定位到其真实 owner；CF 不拥有 Agent 专属状态或第二份 Agent 事实存储。

## 2. 一个格式版本，显式能力集合

当前 effective profile 采用 `schemaVersion = "cfa.effective-profile/1"`，字段为：

- `id`：`local-owner-session`、`pg-session` 或 `pg-trusted-write`。
- `capabilities`：封闭、不可变、无重复、按枚举名称排序的能力集合。
- `execution`、`guarantees`、`limits`、`retention`、`controlRecovery`、`formats`。
- Managed Context 另含完整 `contextCapabilities`，按请求 kind / policyId 声明真实策略。

能力枚举为 `BUSINESS_OPERATIONS`、`CHILD_SESSIONS`、`CONTEXT`、`MEMORY`、`REVIEWED_SKILLS`、`SESSION_FORKS`、`SESSION_UPDATES`、`TURN_PAUSE`、`TURN_PUBLICATION`、`WORKSPACE_OPERATIONS`。

Reader 严格校验完整字段、已知能力、集合唯一性与顺序，以及声明和实际事实的一致性。未知字段、缺失字段和不符合契约的值均被拒绝；读取不会补充默认值或授予权限。

`EffectiveProfileContracts` 是结构合同的唯一 owner：同一 closure 推导动作、保证和材料格式；构造、组合和读取均检查此闭包。保证或材料字符串不能反向授予能力。Offer 只是广告，字段为 `id`、`capabilities`、`guarantees`，不能代替有效 CREATE 回执、容量预留或实际资格。

组合返回新不可变 Value，并重新计算完整规范摘要。原 Session、原回执和原材料引用不被静默扩大或替换；关联仍按原 digest 核实。

## 3. 真实依赖与独立能力

| 能力 | 当前允许的组合与真实条件 |
| --- | --- |
| Session updates | 独立声明正数 update 额度。 |
| Turn pause | 独立声明正数 pause 额度，不要求 Updates。暂停仍绑定原 Turn、原原因、原命令和原恢复事实。 |
| Parent Child | 不要求父会话 Updates、用户 Pause 或提前前台 Publication。Local 使用独立 child barrier；Managed 使用原 child completion / settlement barrier。 |
| Child target | 保留真实配置与权限合同。Local bridge 实际读取目标 configuration；Managed 实际更新目标 RunLimits，并将原返回 revision / digest 钉入子提交。父会话的能力不能代替目标资格。 |
| Memory / Fork / reviewed execution | 在其物理执行分支支持时独立组合；不由构造顺序附带其他可选能力。Reviewed execution 仍须真实资格，声明本身不授予资格。 |
| Managed Context | 当前仍要求 Turn Publication。Context controller 的正常关闭读取前台关闭事实；无该事实会与原 Run 的终止等待形成生命周期环。此条件来自当前机制，不是数字版本排序。 |
| Summary / Retrieval | 两种 preparation 独立声明。Local `ContextOptions` 可只含 Summary 或只含 Retrieval，至少声明一种，每种保留各自策略数量、唯一身份和期限上限。Managed Context 可只含 SUMMARY 策略；两类策略双向组合时共享同一完整 bounds，每种 kind 可声明多个不同 policyId；重复调用同 kind 的追加 helper、冲突 bounds 或超过总策略上限均拒绝。 |
| Workspace operations | 仅 pg-session 分支，具有明确 approval 额度和完整材料闭包；实际 Workspace 绑定与原批准事实仍由相应 owner 核实。 |
| Business operations | 仅 pg-session 分支，每 Turn 的 approval 额度为 1..8，闭包加入 RESPOND、原 prepared-call 保证及业务材料；与 WORKSPACE_OPERATIONS 互斥，同一 Session 由一个 registered operation runtime 拥有。正式装配仍检查原发布目标、适配器、批准、永久回执和独立运行资格。 |

`withManagedSummaries(base, bounds, policyIds)` 可直接创建 Summary-only Context。`withManagedSummaries(base, policyIds)` 继承已声明的 Context bounds。Retrieval 和 Summary 的组合使用相同 typed policy owner；不创建第二套 registry 或执行器。

只声明一种 preparation 时，另一种 registry 显式为空。请求缺少精确 kind / policyId 时，在策略授权 callback、模型调用或 source I/O 之前拒绝，不保留未接纳的命令或材料，不退回默认策略。

## 4. 预算来源与容量公式

能力独立组合时，原运行预算的读取不应要求额外的 Session Updates 配置快照存在。

Managed Child 的工具 / Provider 溯源查询，以及 Summary 的共享模型账本绑定，读取同一原执行帧的 `runLimits`。该帧已在 `origin → PostgresSessionConfigurations.verifyRun` 中与原 SUBMIT 的完整限额核实；原 deadline 保持。旧 `original.configuration` 也是原 Run 的冻结配置，本次修复消除的是其必须存在的额外前提。不能用当前 Session 配置或当前默认值替代它，也不能在重试时给已发生执行重新分配更大预算。

每个 Profile 均精确校验 Session 命令容量：

```text
2 × maxAcceptedTurns
+ maxExtraCancelCommands
+ maxAcceptedTurns × maxInteractionsPerTurn
+ 2
+ maxSessionUpdates
+ 2 × maxSessionPauseCauses
+ 2 × maxChildGoals
+ Memory(maxContributions + maxSourceRevocations)
+ 2 × Context(maxPreparations)
```

未声明的能力贡献为 0。所有乘加均检查溢出。十二个 Session 计数字段完整存在；未启用的 Updates / Pause / Child 额度明确为 0。

`restrictSessionLimits` 只缩小原 turns / queue / input 上限，保留其他能力、原执行域、qualification reference、材料和策略，重新计算上述容量；实际接纳和资格仍由原 owner 负责。

### 4.1 摘要来源窗口与最终模型输入

`RunLimits.maxInputMessages` 限制每次完整的最终 Provider request，包含 SYSTEM、采用的 Context 和本次用户输入。验证 Summary 所需的原历史窗口受独立的既有工程上限约束；不能先用较小的最终消息预算裁掉原窗口，再要求 Summary 仍匹配这个被改变的前缀。

仅本次 SUBMIT 明确选择 Summary 时，历史 owner 保留该 Summary 原始输入窗口至当前所选历史边界的完整连续事实。Local 根据原 Step 的 kept / omitted 身份与 digest，从 Session 事实恢复原 raw 窗口，并在下一轮有界读取中逐条匹配。Managed 从原 SUBMIT、原 Summary source cut、原 Step proof 与原 input frame 读取窗口，再与同一 Session / horizon 的有界 canonical history 逐条匹配。更早的历史不能插入摘要前面；已保存的 Summary 或 prefix 不能充当历史事实补回读取结果。

缺失、变更、不连续或超出读取上限的原窗口拒绝采用；未闭合 Tool 的既有恢复与事实校验继续先执行。原 omission、来源可用性和权限、Context revision CAS、完整前缀校验，以及最终消息、字符、token 和成本预算均由原 owner 保持。压缩后仍超限时，在 Provider I/O 前拒绝，不能静默丢弃当前输入或扩大原预算。未选择 Summary 的运行及 Retrieval 保持普通历史尾部选择。

Managed 已接受的 SUBMIT 若在有效 canonical snapshot 上被明确判定无法选择原 Summary 窗口，必须由原 Session Authority 经既有 Turn lifecycle 终结为 FAILED，保留原接纳回执，不创建 Run 或 Provider 调用。该事务核实原命令和 candidate 捕获的当前 Session head / revision；用户显式选择的旧 history horizon 仍按原请求核实，不能误要求它等于最新 head。原 deadline、取消、已经 BOUND 或 TERMINAL 的赢家不被覆盖。数据库读取、原 proof 或 digest 完整性故障保持原故障分类，不能一概伪装成请求拒绝；未设置 caller deadline 也不能使明确的来源不匹配无限留在队列。

## 5. Host 配置

作者入口与当前运行条件如下；能力声明不能替代实际运行材料及对应资格。

| 入口 | 当前支持范围 | 实际运行条件 |
| --- | --- | --- |
| SDK / Local Harness | 嵌入式模型与工具循环、进程内 Session；按所选适配器组合能力 | JDK 17+；不要求 CF 或 Managed Service。 |
| 独立 Managed READ 应用 | 公开 `ManagedApplicationFactory`，支持发布内静态资料及原固定资源合同下的在线 Java READ callback | 发布与运行入口要求 JDK 21+；准备 CF、PostgreSQL、Release 与持久执行域；在线资源需当前企业权限，正式 Reviewed 装配仍检查原运行资格。 |
| 独立 Managed 业务 WRITE 应用 | 同一 `ManagedApplicationFactory` 的 `BusinessWrite` 声明与原 `ManagedBusinessAdapter`；`businessAssembly` 装配 `PostgresManagedBusinessRuntime` | JDK 21+；使用 pg-session / BUSINESS_OPERATIONS、原固定在线资源与永久回执合同、当前业务权限、实际测量与独立 ACTIVE 资格。当前公开发布入口拒绝与 Context、Child、Reviewed Skills 或显式 Managed model accounting 声明混装。 |
| 第一方 Managed Workspace | 固定 Workspace 写入材料、批准、原操作回执与恢复闭包 | 对应 Workspace runtime 核实实际资源和运行材料；与 Business operations 互斥，能力声明不证明生产资格。 |
| 第一方固定 Refund 参考入口 | PG_REFUND_EXACT 的专用 SQL、批准、原目标回执与恢复闭包 | Orders starter 明确为 PREVIEW；其 INTEGRATION_TEST_ONLY 证据不授予生产 LIVE，也不替代通用 Business 应用的原目标合同。 |
| 当前 Managed Code 产品与 Git resource worker | 同机产品装配及受约束的 Git 操作 | Managed 主进程要求 JDK 21+；Git resource worker 的启动门禁严格要求 JDK 17，须独立配置 `worker.jdkHome`。 |

当前 Managed Code 配置要求带明确端口的数字 loopback HTTP endpoint，并核实 Product、Service 与 worker 使用同一个规范化 `user.home`。这些条件属于该产品装配，不能外推为 CF、Local SDK 或所有 Managed Service 的部署条件。编译目标为 Java 17 不代表实际发布 JVM 可以绕过运行前提；验收应分别记录编译 JVM、主进程 JVM 与 worker JVM。

实际入口见[独立 READ 应用](../../examples/managed-application-standalone/README.md)、[通用业务 WRITE 消费者](../../examples/campaign-publish-consumer/MANAGED.md)和 [Service 装配](../../services/longo-service/README.md)。运行门禁由 [`ManagedSessionProductHost`](../../product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/session/ManagedSessionProductHost.java)、[`ManagedProductConfiguration`](../../product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/session/ManagedProductConfiguration.java) 与 [`GitResourceWorkerMain`](../../product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/session/GitResourceWorkerMain.java)核实。当前支持范围以本表及现行装配为准。

当前 READ starter 的 Host 配置只接受 `cfa.managed-read-host/v1` 的完整当前形状。`sessionControls`、`sessionForks`、`children` 是闭合的可选声明，不再用 schema 版本号选择能力组合，也不另增一份 Host capabilities 真值。该 READ 配置不会隐式切换为 Business 或 Workspace 写入装配。

`sessionControls` 的两个字段分别为规范字符串计数：Updates 0..65536，Pause 0..1024；只为正额度加入对应能力。两者均为 0 时必须省略声明，显式的 0/0 对象会被拒绝。Fork 不要求 controls。

当前 first-party Child Host 分别装配父会话和目标：可选 controls 与 Fork 只作用于父会话；没有这些声明时，父会话只具备 Child 能力。目标独立具备 Publication 和额度为 1 的 Updates，用于每个新 Child link 的首次配置。父 Child 接纳事务先保留原 link，不执行目标命令；稍后的既有 PostgreSQL Child dispatch 事务使用同一 Connection 完成目标 CREATE、初始化 UPDATE、首 SUBMIT，以及 link/work/dispatch evidence 落库。该原子性限于同一实际事务源的 dispatch 阶段，不跨越此前的父接纳事务。后续 goal 复用同一 configuration；若 revision、digest 或完整 RunLimits 不再相同，原 owner 拒绝继续，不能用第二次 update 替换原事实。这是该 starter 对现有 link 协议的最小目标声明；直接 target registration 的独立配置能力、权限与 qualification 校验保持不变。

### 5.1 企业接入与原事实

[企业接入指南](ENTERPRISE_ADOPTION.zh.md)组合已有身份、在线业务资源、默认模型预览和原结果核验。`ManagedApplicationAccess` 不拥有用户目录或授权缓存；原稳定 owner 的当前权限、在线资源 READ 权限与管理身份分别提供。在线资源使用显式 kind 与固定 authority/account/namespace/resourceId，参数不能改选目标。

结果派发、原观察保留、后续采用和内容披露是不同边界。在线 READ 采用复用原 receipt 与 Step-source proof；历史与模型预览复用当前资源披露门。默认预览是有界内存显示，不是原 Turn 完成或继续执行的凭证。状态查询与业务正文权限可分别判断。

`ManagedAgentService.operations(...)` 借用已装配域的原 operator/recovery，不创建第二 Host；`DurableOperationsHttpHandler` 可挂载到既有网关后的管理入口。核验以原最终调用、原 binding 和真实业务证明提交原 Effect 结果；HTTP 丢响应不证明未提交，取消不被重新打开。任意第三方 WRITE 的目标合同与发布资格仍须独立成立。

## 6. 原副作用与取消

可信写材料关联检查 execution contract 和原 digest，不按可选能力的数字位置拒绝 Memory / Child / Fork 等合法组合。原 actor、binding、release、request、policy、批准及结果关联保持精确。

CI 参考适配器在状态查询失败后，仍检查原 CF Run 是否已有停止意图。只有该原意图存在，才使用原操作键、输入和 stopIntent 请求独立取消。只有取消或查询明确返回终态才能结算原 Effect；查询失败不能被解释为取消成功。原 UNKNOWN 诊断保持，不创建新的 Effect 或提交业务调用。

## 7. 验证边界

实现正确性、故障收敛、接入成本和真实任务质量需要分别验证。
沿用 [Coding / Cost / Causal / Chaos 评测](EVALUATION_BASELINE.zh.md)，不创建平行评分系统。
摘要、重试、Memory 维护与回读计入同任务总成本；测试数量不能代替任务成功率、
误拒率、总成本或延迟。跨框架比较必须冻结双方制品与共同 oracle，
一个输入形态的通过或拒绝不能外推为整体优劣。