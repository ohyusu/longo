# Longo 0.1 发布标准与证据矩阵

[English](RELEASE_CRITERIA.md) | 简体中文

本页列出 Longo `0.1.0-alpha.1`（Developer Preview）的候选版本验收条件。各项能力的发行状态见对应版本的发布说明。

## 1. 0.1 承诺

0.1 的目标是可嵌入的 Java Agent Framework & Runtime：

1. Tiny Kernel 唯一拥有 model → tool → model 因果循环；
2. exact ToolCall、schema、`READ_ONLY/WRITE`、`UNKNOWN`、deadline/cancellation 和 finalization fail closed；
3. Harness 使用 concrete typed seams 逐 Step 物化并冻结能力；
4. `HarnessExtension` 负责静态 package delivery/assembly，不增加 Generic Plugin OS；
5. Session、Governance、Skills、Provider、Product 和协议 adapter 不反向进入 Kernel；
6. Durable 只有达到本页的 promotion gates 后，才能从 Developer Preview 晋级。

公共内容边界采用四套窄代数：ordered message content、resource descriptor、
Tool-result payload 与 JSON/free-form Tool input。冻结 API 前，必须沿真实生产类型、
codec、digest 和异构 Provider adapter 验证，不能使用平行 proof-only 模型替代。

MCP、A2A、Marketplace、动态 JVM package loader、IDE/UI、Multi-Agent 和通用 workflow DSL
不是 0.1 Kernel 的完成条件。相关能力须位于独立的 typed/protocol edge，并单独声明成熟度。

## 2. 状态和证据规则

| 状态 | 含义 |
|---|---|
| PROVEN | 记录了当前候选、范围、环境、命令和原始结果，足以支持具体声明 |
| IMPLEMENTED | 代码存在，尚缺声明所需的真实环境、故障或长期证据 |
| PREVIEW | 可用于评估，API、运维或兼容边界尚未稳定 |
| EXTERNAL | 资格依赖真实凭据、系统、平台或设计伙伴 |
| MISSING | 实现或必要合同尚不存在 |

每个候选建立独立结果表，绑定源码 commit/tree、制品摘要、工具链、日期与环境；
记录通过、失败、跳过和未执行项。跳过不能计为通过，子集复验不能与所属完整套件重复计数。
失败后修复、续跑或定向复验应保留原记录，并说明最终覆盖范围。
没有证据的字段保持未验证，不从本页的要求推定结果。

## 3. 候选资格矩阵

| 范围 | 必须验证的合同 | 独立资格与限制 |
|---|---|---|
| SDK 构建 | JDK 17+ 默认 reactor、文档、公开 API 和实际发布装配的 clean verification | release bytes 使用发布流程固定的 JDK；Desktop 源码入口与 Managed 产品图另需 JDK 21+ 和配对依赖 |
| Tiny Kernel | exact ToolCall、schema、terminal status、UNKNOWN、取消/期限、完整 transcript 和 final admission | 新 Runner 通过同一 conformance，不能把同一事实解释为更弱语义 |
| Adversarial reliability | `evals/reliability/scenarios-v1.json` 的 exact oracle/test selectors 与 manifest honesty | 真实大型 JVM 仓库修复与 Durable 外部写入丢失响应后的恢复需要独立验证 |
| Coding / Cost / Causal / Chaos | `evals/baseline-v1.json` 和 `evals/evaluation_baseline.py` 绑定 exact argv、digest、耗时与 revision | 真实模型、账单、反平衡 cache、外部事务、OCI 多平台及长期 soak 按 Lane 独立晋级 |
| Harness Step composition | Provider/Contributor/Admission、limits、duplicate/failure handling、immutable snapshot 与 digest | 新 seam 先声明组合语义，并验证 schema/binding drift |
| 内容代数 | InMemory/File/PostgreSQL-column/Durable codec、请求 digest、异构 Provider projection 及负向矩阵 | 每种 modality 同时证明 authority、上限、exact identity、持久化和至少两个异构 adapter；`Reference` locator 不虚构远端字节摘要 |
| Harness Extension Delivery | 非 reactor 独立 artifact 消费、typed seams、Host provenance、内外同路径、冲突早于 Model、失败原子性和完整 SHA-256 provider identity | manifest 不授予 trust/permission；显式传入的 `AutoCloseable` provider 仍为 borrowed；generation 切换和 retention 另验 |
| ACP edge | initialize/new/prompt/update/cancel/close、并发 start/close 和真实 stdio peer | 独立 profile；保持 Kernel/Harness 无 ACP 依赖，真实 IDE 接入单独取证 |
| MCP edge | 当前 Local READ adapter 的 bounded catalog、current authorization、first-write cancellation、next-Step drift、possible-dispatch 零盲重试和 cleanup | 使用 fixture 固定的官方 peer 验证；不得据此宣称 Managed WRITE、完整 MCP、Resources/Prompts authority 或 durable MRTR 已支持 |
| Generic Plugin Runtime | 当前不提供 Service Registry、动态 DI/unload 或通用插件操作系统 | 只有真实需求证明 typed/static 方案不足后才重新立项 |
| Local Governance | typed Tool/final/Step admission、Approval/Policy 和 canonical Step attestation | 独立安全复核、持久 audit/attestation 运维证据；不维护第二份 Runtime truth |
| Context provenance | `MessageRole.CONTEXT` 的非权限边界；Provider 身份进入 Provider view，不变成 Session 权限 | 所有 adapter 使用同一 provenance contract |
| App Server 审批 | requested/auto-approved/resolved 两阶段 receipt；权威 resolved 物理写出后才释放 Tool；断连 fail closed | 多进程/网络 Host 另验 reconnect、dedupe 和 authority |
| File Session | file force、atomic move、目录 force 失败的 `session.commit-uncertain`、crash/filesystem/upgrade/容量 | Windows 默认 provider 的原子可见性不等于目录项断电持久；需要断电承诺时选已验证 backend |
| PostgreSQL Session | 当前 schema 的并发、commit UNKNOWN、restart、HA/PITR 和 soak | codec/unit 通过不能替代真实数据库 gate |
| Provider adapters | recorded corpus、dependency-removal、indexed stream、opaque continuation、stable Tool ID/usage、SDK retry=0 | native/Spring live differential、协议升级、限流/断连和负载另验；新增 native adapter 按 fidelity evidence 晋级 |
| Longo Code | Product 分层、协议、工作区归属和失败边界 | 在线模型、真实任务、隔离执行、平台签名、安装升级/回滚和 soak 分别取证 |
| 命令 containment | `UNCONFINED` 运行不得宣称完整后代清理；root exit/观测列表为空不证明不会晚写 | 需要封闭命令边界时验证 OCI/OS confinement；每次执行分别报告 boundary、backendCleanupVerified 和 cleanupProven |
| Public API | 从候选实际 JAR 生成并逐项审查完整台账差异 | 当前发布范围由 manifest 定义；内部同版 Protocol/codec 与 tests 附件不升级为稳定 SDK API |
| CompileFlow Process bridge | 固定配对 revision 的可选 profile、真实业务 Process/Agent 组合与升级 | 与 Kernel 隔离，并使用与当前候选配对的 CompileFlow 制品 |
| Process-native Durable | stable topology、同路径 rematerialization、portable evidence、exact drift rejection、occurrence-frozen recovery、approval Wait 和 finalization Effect/reduce | 先完成当前 profile，再通过第 4 节全部晋级门禁 |
| Supply chain / release | 完整源码归档、当前 API、候选仓库消费者、source/Javadoc、license/SBOM、checksum、签名及 provenance | 以 `scripts/release-modules.txt` 和 `scripts/release-artifact-variants.json` 展开精确集合；当前 19 个 Java 制品、parent/BOM 及附件共 80 个 Maven payload 身份，逐项核验制品内容 |

发布消费者必须分别覆盖实际 staged 制品的 all-modules 编译、仅直接依赖 API/Core（Core 传递引入 Protocol）的执行循环、
File plain/BOM、Protocol/HTTP 各自的 BOM 消费和允许的内部 tests 附件。
本地 SNAPSHOT smoke 不等于正式 release 消费资格。签名 ZIP 的集合、bytes、checksum 和
签名须全部匹配实际 manifest；两个发布 job 的未签名摘要必须一致。
Central 上传只能是显式的 USER_MANAGED 阶段；最终公开发布另行授权。
详细命令与证据保存边界见[发布流程](../RELEASING.zh.md)。

### 运行状态与事件解读

- `AgentEventCodes.MODEL_RESPONSE_OBSERVED` 表示模型边界已收到结构有效的响应。`TOOL_SUCCEEDED` 表示工具返回了通过本地输出校验的成功结果。会话提交状态要从 Session 日志读取。
- `AgentRunState.RUNNING` 是非终止状态。处理已接收的输入时，`settleRun` 使用原 Run 的终止事实；`reconcileStoppedRun` 要求确认原 Run 已停止，再按原消息核对日志。
- `ModelAttemptStore.observeCall(runId, callId)` 在一个观察点读取已记录的物理尝试。区分“不支持观察”、成功读取空列表和已有用量记录，分别处理。

## 4. Durable promotion gates

每个候选必须在真实生产路径中验证下列合同：

- exact Process Version/source 是 Durable Kernel identity；
- Provider 与 Tool 是普通 `execution="effect"` Action；
- Tool policy 直接生成 `manual/retry/reconcile`；
- 无第二套 Effect registry；
- engine Effect id 是稳定 idempotency key；
- invalid Tool/args 在 Effect dispatch 前闭合；
- static deployment/binding 绑定完整 Agent contract、native application deployment artifact digest、完整 Model/Tool universe 与 policy digest；Runtime Generation 只作运行诊断，不作为恢复身份；
- 首个和后续每个 Provider Step 都执行 prepare/materialize/admit/provider，同一条 topology；
- committed `DurableStepEvidence` 持久化 exact model/options/conversation/visible Tool binding 与 Step digest；
- dynamic Context/Tool subset/Model/options 只在 static universe 内演进；
- finalization candidate/decision 被持久化冻结，外部 `Effect` 只产生 decision，确定性 reduce 处理 ACCEPT/CONTINUE/REJECT；Gate 本身不持久化；
- exact-call `REQUIRE_APPROVAL` 在 policy Effect 提交后进入 CompileFlow Wait；批准前无 Tool Effect，one-shot WaitToken 完成后确定性恢复；
- 恢复时 Runtime/model/tool/binding mismatch fail closed。

晋级 Supported 前必须全部完成：

1. exact-call approval Wait 的 Product token 保护映射、Outbox delivery、stale/tamper 与 crash/reconnect 证据；
2. 当前 Process-native 路径的 PostgreSQL commit-before/after-response、lease、retry、reconcile crash matrix；
3. normal/reconciled/unknown Tool 的真实外部业务事务验证；
4. 历史 deployment、Runtime Generation、Process Version、action bean 和 artifact 的部署/淘汰合同；
5. 至少一个独立设计伙伴系统与 24h/7d soak。

## 5. 发行材料

每个候选至少归档：

- clean build 与逐模块 surefire/failsafe 原始报告；
- 当前 public API ledger 与 diff；
- source/Javadoc/DocLint、dependency convergence、license/SBOM；
- 候选 JAR/POM/checksum/signature/provenance；
- Provider/Session/Durable 所有被声称能力的同版本故障证据；
- 已证明、未证明、回滚和已知限制清单。

在线测试使用专用、可轮换的凭据。

## 6. 发布顺序

1. 稳定 Kernel/Harness/Extension contracts；完成 Content Algebra proof gate 后再冻结 Public 1.0 API ledger；
2. 完成默认及可选 profile 的 clean verification；
3. 分别晋级 Provider、Session、Product 与 Durable，不互相借证据；
4. 完成供应链、升级/回滚和安全演练；
5. 只有矩阵中产品承诺全部达到 PROVEN，才发布对应稳定标签。

Durable 语义见 [架构文档](../architecture/LONGO_ARCHITECTURE.zh.md)与[一致性验证](DURABLE_CONFORMANCE.zh.md)。
