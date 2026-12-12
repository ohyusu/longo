# Longo 威胁模型

[English](THREAT_MODEL.md) | 简体中文

本文说明开发者预览版面临的安全风险、Longo 提供的防护措施，以及应用和部署方仍需验证的事项。各组件的职责见[架构指南](../architecture/README.zh.md)。使用这些防护前，请针对实际版本和部署环境进行验证。

## 1. 方法、范围与停止线

本模型结合 [NIST SSDF 1.1](https://csrc.nist.gov/projects/ssdf) 的风险建模、数据分类、
依赖/provenance 要求，以及
[OWASP Top 10 for Agentic Applications 2026](https://genai.owasp.org/resource/owasp-top-10-for-agentic-applications-for-2026/)
对 goal hijack、tool misuse、excessive agency、memory poisoning 和 cascading failure 的分类。

范围包括当前 API、Local Runtime、governance、Skills、Spring AI、Session、OTel、CLI，
以及 CompileFlow Process/Durable adapter 的安全接缝。Provider 服务、业务 Tool handler、
数据库/文件系统、Collector、身份系统和应用装配属于外部系统，但它们跨越的边界必须
在本模型中明确。

三个停止线：

1. 模型输出、远程 Context、Skill、MCP 声明以及将来可能接入的远程委派声明均不构成本地授权；
2. 已 dispatch 的 Provider/WRITE 无法证明未提交时永远不能按失败自动重试；
3. Runtime 不是 sandbox，不能把 schema/policy/approval 宣称为 JVM/OS 隔离。

## 2. 资产与数据分类

| 资产 | 分类 | 必须保护的性质 |
|---|---|---|
| Provider/API/数据库凭据 | Secret | 不进入 message/event/trace/session/audit；最小权限与轮换 |
| system/user/context/model 内容 | Confidential，可能含个人/业务数据 | 最小留存、明确投影、默认不进 OTel/audit |
| Tool arguments/results 与 request metadata | Confidential；WRITE 还具完整性风险 | schema、授权、exact-call approval、不可被事件旁路泄漏 |
| Agent/Tool/Step/Governance 定义 | Integrity-critical | immutable snapshot、digest、版本绑定 |
| Run/Turn/Message/ToolCall 与 Governance grant/approval ID | Operational | 唯一、作用域正确、防重放；仍按可关联数据保护 |
| Session transcript | Confidential + integrity-critical | 角色/identity/closure 校验、原子提交、租户隔离 |
| Durable Effect/Outbox/Trigger truth | Safety-critical | commit/UNKNOWN 语义、认证、加密、期限、去重 |
| Attestation/SBOM/provenance | Integrity-critical | append/hash chain、签名/摘要、可验证来源 |
| 原始 Agent 事件/日志 | 携带内容时属于敏感数据 | 订阅者授权；导出或持久化前过滤内容；访问和保留策略 |
| 脱敏 trace/metric/audit | 运行数据，可能间接敏感 | 允许列表、低基数、访问与保留策略、防篡改 |

File Session 和 File Attestor 本身不提供静态加密。需要静态加密的部署必须由受控文件系统、磁盘或
外部 secret/data service 提供；没有这些控制时不得放入高敏感生产数据。

## 3. 信任边界

```mermaid
flowchart LR
    U["Untrusted user / remote context"] --> R["Agent Runtime"]
    P["Untrusted Provider output"] --> R
    R --> V["Schema + transcript validation"]
    V --> G["Exact Tool admission gate"]
    G --> T["Host Tool handler"]
    R <--> S["Session Store"]
    R --> A["Attestation / domain events"]
    A --> O["OTel / audit consumers"]
    R <--> D["CompileFlow Durable boundary"]
    T --> X["External side-effect system"]
```

- **Untrusted → Runtime**：所有文本、Provider response、stream fragment、Session 文件/行、
  Skill package 和 Trigger payload 都需要边界校验；Java 类型本身不是信任证明。
- **Runtime → Tool**：只有 complete authoritative ToolCall 通过整批 closure、schema、预算与
  单一 Host-composed exact Tool admission gate 后才能 dispatch。Governance/Product 可以在 gate 后端
  拥有 policy/approval，但这些概念不进入 Kernel Tool contract。
- **Runtime → external Effect**：取消 future 不等于外部取消；truth 由业务幂等键/reconcile
  与 Durable journal 共同决定。
- **Runtime → observation**：event 是领域事实；OTel 是脱敏投影；attestation 是版本证据；
  三者不能互相冒充。
- **Library → application**：应用拥有 Provider/Tool、executor、DataSource、OTel SDK、凭据、
  网络和 OS 权限，也承担相应最小权限与隔离责任。

## 4. 威胁登记表

状态含义：IMPLEMENTED 表示已有实现控制及相应验证入口，不表示当前候选已通过这些检查；
PARTIAL 表示控制还依赖宿主或真实环境；EXTERNAL 表示必须由部署方验证。
测试结论须绑定实际版本、环境与执行记录，不能由本表或历史探针结果推定。

| ID | 威胁与攻击路径 | 当前控制与验证范围 | 状态/剩余风险 |
|---|---|---|---|
| TM-01 | direct/indirect prompt injection 改写目标或诱导越权 | 模型不拥有授权；exact Tool binding/schema 与 Host Tool admission 独立于模型执行；Context 以有界 typed projection 进入 Step | PARTIAL：无法“过滤掉所有注入”；部署必须最小化 Tool 能力 |
| TM-02 | goal/tool hijack 与 excessive agency 导致高影响动作 | Runtime-owned loop；`EffectKind.READ_ONLY/WRITE`；完整批次 preflight；WRITE 默认串行；Governance/Product 在精确 dispatch gate 拥有授权 | IMPLEMENTED（Local 因果语义）；真实业务权限仍 EXTERNAL |
| TM-03 | 截断、重复字段、参数 smuggling 绕过 Tool contract | offline Draft 2020-12；strict JSON parser；duplicate/trailing/remote-ref 拒绝；截断 ToolCall 不执行 | IMPLEMENTED：schema/parser/fuzz/conformance |
| TM-04 | Provider/WRITE timeout 后盲重试造成重复收费/写入 | `MODEL_OUTCOME_UNKNOWN`/`TOOL_OUTCOME_UNKNOWN`；Local 终止；Durable exact Effect + reconcile | IMPLEMENTED（语义/PG artifact）；真实系统 reconcile EXTERNAL |
| TM-05 | 伪造/重放 approval/grant 或替换获批参数 | Governance/Product 将授权绑定 exact ToolCall、actor、scope 与 expiry，并在唯一 Tool gate 校验；跨 restart 的 approval 必须降级为通用 Durable Wait/Trigger，而不是 Kernel 或 Tool primitive | PARTIAL：Durable approval/Trigger、部署身份源与密钥轮换仍需真实故障和重放证据 |
| TM-06 | Session 跨租户读取、身份碰撞或 transcript poisoning | namespace + SessionId；角色/MessageId/ToolCallId/closure 校验；atomic optimistic append；初始 schema 命名唯一约束；损坏 fail closed | IMPLEMENTED（PG 并发、故障与恢复检查）；数据库 RBAC/TLS、备份/KMS、托管 HA/PITR 与跨区域 RPO/RTO EXTERNAL |
| TM-07 | 恶意 Provider stream/event/Skill/Session 耗尽 heap、线程或队列 | payload/nesting/token/character/event/session/skill hard caps；run/subscriber/tool-task admission；无 unbounded retry；Local load/resource gate | IMPLEMENTED（Local synthetic）；PG/Durable/Collector 24h/7d 曲线仍 EXTERNAL |
| TM-08 | Tool handler 读取宿主文件、网络或凭据并逃逸 | 工具处理函数只接收有限的调用数据，但任意 Java 代码仍具有进程权限。内置产品宿主在预留新任务状态之前检查所配置的 OCI 运行器或本地沙箱程序，这并非隔离或清理证明。本地命令沙箱限制写入和网络访问，不能隔离所有宿主可读文件 | EXTERNAL/high：高风险 Tool 必须进隔离进程/container，使用短期凭据和网络 allowlist |
| TM-09 | 敏感 prompt/argument/result 经 event、trace、audit 泄漏 | 可持久化的 Tool 生命周期事件不带参数/结果原文；原始 Agent 事件可能包含生成文本（`model.delta`）、参数片段（`model.tool-call-delta`）及适配器属性（`model.provider-event`）；必须控制订阅者权限并将这些事件视为敏感数据，自定义订阅者或 CLI 事件日志不等于脱敏导出；File Attestor 只存 digest/有界 metadata；OTel strict allowlist 丢弃 delta/provider attrs | IMPLEMENTED（生命周期事件与本地 SDK；Collector 最终出口仍须注入扫描）；交互订阅者授权及 custom adapter/backend 保留策略 EXTERNAL |
| TM-10 | 恶意 Skill/adapter 或依赖供应链替换执行逻辑 | Extension provenance、Skill digest、Manifest/Run/Turn snapshot；pinned Actions、SBOM/license policy、SHA256、OIDC attestation workflow、CodeQL/OSV | IMPLEMENTED；首次真实 tag/provenance 与独立复核 EXTERNAL |
| TM-11 | cancellation/deadline race 在 terminal 后继续 Provider/Tool/Session work | active-boundary cancellation、late delta rejection、safe turn boundary、runner close ownership、race tests | IMPLEMENTED（协作式）；同步阻塞第三方代码不能被安全强杀 |
| TM-12 | 并行 Tool 竞态、WRITE 重排或半批 transcript | WRITE 串行；有界 READ_ONLY work 不获得 replay/idempotency 承诺；assistant intent 在 dispatch 前独立提交，ToolResult 按调用原序逐项提交；重开先闭合未决项而不自动重放 | IMPLEMENTED（Local 因果边界，不表示 intent 与完整结果批次跨执行原子提交） |
| TM-13 | SQL/文件路径注入、损坏记录、危险 schema 或 commit 边界断连 | 参数化 JDBC、namespace 非 SQL 拼接、固定 migration location、strict JSON、normal row locks、repeatable-read、已发布 migration 冻结政策、UNKNOWN reload resolution | IMPLEMENTED（PG/File 与 commit 两侧 fault injection）；首次发布后的真实 schema upgrade、数据库代理/切换差异待矩阵 |
| TM-14 | telemetry cardinality/费用攻击或把观察数据当 truth | metric 只有有限 outcome；固定 span/event name；ID 只在 trace；schema v2/sequence/terminal fail closed | IMPLEMENTED（本地 SDK；Collector 协议边界须独立验证）；backend/长稳 EXTERNAL |
| TM-15 | build/release workflow 被第三方 action 或制品替换 | Actions 固定完整 SHA；Dependabot 更新；JDK/tool versions 固定；source/Javadoc/legal/SBOM/checksum verifier | IMPLEMENTED；仓库 branch protection/tag attestation EXTERNAL |
| TM-16 | 错误配置把 Local/File/Preview 能力当生产 exactly-once/security boundary | README、SECURITY、release matrix 与 module contracts 明确负面承诺；UNKNOWN 不降级为 success | PARTIAL：仍需要部署审查与运行演练 |
| TM-17 | audit 文件被替换、原 inode 被截断/追加、磁盘耗尽或 crash 留下半条记录 | 独占锁、path identity、已提交 byte length、hash chain、同步 force、poison；ENOSPC、进程 halt 和跨文件系统恢复检查 | IMPLEMENTED（单 writer/local process scope）；恶意管理员、硬件掉电、remote immutable archive/签名与长稳 EXTERNAL |
| TM-18 | Coding command 已 dispatch 后 reader/timeout/child 失败被误报为普通 failure，patch recovery 覆盖外部修改，或容器 client 退出却遗留 workload | 命令记录区分派发前和派发后的失败。本地操作系统沙箱限制写入与网络访问，但不能提供持久化清理证明。OCI 固定镜像摘要、平台和资源上限，将 cid/env 留在宿主，使用受限环境及创建握手，启动前持久化原容器 ID，清理时核对退出凭证、非强制删除及原 ID 不存在；证据缺失即 UNKNOWN。补丁恢复依靠备份、日志、哈希和权限检查 | IMPLEMENTED（宿主进程、本地沙箱及 OCI 防护）；实际操作系统沙箱、Podman/Docker 引擎、Linux rootless/rootful/SELinux、宿主崩溃后的清理以及恶意仓库均需单独验证；EXTERNAL/high |
| TM-19 | Coding benchmark 在 Host 上执行恶意测试、读取凭据/宿主文件，或用可变镜像、残留容器、不完整测试报告、镜像构建遗留 tracked drift、缺失/链接型离线依赖、篡改 Git 控制元数据和修改隐藏测试伪造任务成功 | task-image preparer 只接受 task-specific `image@sha256`/linux-amd64，核对 frozen HEAD，在无 host mount 的 disposable overlay 上 reset 后复核 clean tree，并有界复制 workspace 与 `/root/.m2/repository`；command HOME 拒绝符号链接，cache 摘要进入 comparison identity，缺失时 fail closed。Digest-bound Maven settings 固定 release/plugin `updatePolicy=never`、`checksumPolicy=fail`、snapshot disabled、`network=none`；OCI v3 固定 JVM user home，防止 Maven 写入 `/testbed`。Product Host command 映射回 `/testbed` 并使用 workspace 外 artifact/command HOME；trial 复核 `.git` 元数据，再用隔离 Host Git 从 frozen base 提取 patch并拒绝 verifier test-path overlap；fresh verifier 无网络/host mount/Provider credential，test patch 先于 candidate patch，有界 Surefire XML 要求 exact F2P/P2P；每个容器删除未确认不得 settle | IMPLEMENTED（synthetic control-plane）；真实任务 image、离线 cache 完整性、多任务 setup、跨平台 uid/rootfs/VM、上游 parser/scorer 交叉复现与恶意仓库仍须独立验证，EXTERNAL/high。准备成功不表示模型试验成功 |
| TM-20 | 用户把本地文件拖到 Composer 之外，Chromium 默认导航使共享 Renderer 离开 Java-issued App Origin | Renderer 在认证前只按 `DataTransfer.types=Files` 取消全窗口默认 dragover/drop，事件仍传播给 Product-owned Composer staging；Electron Main 另以 exact-origin `will-navigate` 独立拒绝越界 | IMPLEMENTED（事件传播与文本负样本控制）；真实 Chromium 的 Composer/outside drop 和打包生命周期须独立验证 |

TM-19 的上游交叉复现必须分别覆盖健康基线、resolved candidate 与多任务，比较原始测试集合和评分。
研究 evaluator 还存在独立的供应链许可边界：上游根 `LICENSE` 与部分实际执行文件的 SPDX 标识不一致。
源码直跑须先完成文件级许可复核并在 clone/执行前明确确认研究用途，不进入默认商用 CI 或发布链，
也不随 Longo 分发。用途确认不替代许可授权；具体约束见 [安全政策](../../SECURITY.zh.md)。

## 5. 安全不变量与验证位置

1. **未准入代码不可到达 handler**：`AgentLoopRunnerConformanceTest` 覆盖 schema、truncate、
   exact Tool admission、取消与整批失败；Governance/Product tests 分别检查其 policy/approval lowering。
2. **不确定结果不可变成 success**：Local conformance 覆盖 Provider/WRITE possible-dispatch
   后 UNKNOWN；`DurableAgentProcessTest` 与 CompileFlow occurrence-plan/Worker tests 检查 UNKNOWN
   留给 Process Effect recovery、恢复计划随 occurrence 冻结、正常/恢复结果共用 schema。
   adapter 的 PostgreSQL response-loss、租约回收与跨 Worker reconcile 必须针对实际运行图、
   数据库与候选制品执行，不能把 compiler-only 证据当成数据库 crash 证据。
3. **会话损坏不可进入 Provider**：API transcript tests、File/PG Session tests 覆盖角色、ID、
   closure、损坏和并发。
4. **内置遥测与证明记录的投影排除敏感内容**：`FileStepAttestorTest` 与
   `OpenTelemetryAgentObserverTest` 使用恶意属性/内容扫描。
5. **资源不能无界增长**：`ResourceBoundsContractTest`、runtime conformance、parser mutation、
   store capacity tests 与 `AgentLoopRunnerSoakTest`；跨 PG/Durable/Collector 的长时
   RSS/heap/queue/disk 仍需 24h/7d soak。
6. **发布输入可追溯**：`check-release-source.sh`、同 JDK 双构建哈希门禁、`verify-release-candidate.sh`、`verify-sbom-policy.sh`、CodeQL、OSV、
   dependency review 与 tag attestation workflow；Central 无凭据作业把已验证 commit SHA
   传给受保护签名作业，后者按 SHA checkout 并再次验证 tag，拒绝环境审批期间的 tag-move TOCTOU。
7. **审计故障不能旁路 dispatch**：`FileStepAttestorTest` 覆盖 path/inode/size 变化；
   `run-persistent-audit-conformance.sh` 在独立受限卷覆盖 process halt、真实 ENOSPC、
   partial-tail rejection、跨文件系统 copy/hash/重开和连续 force。

任何修复若改变 Tool/EffectKind/UNKNOWN/Session/event schema，必须同时更新对应契约、负面测试、
兼容迁移说明与本登记表，不能只添加注释或 denylist。

## 6. 1.0 安全门禁

进入 GA 前必须保存：

- 当前 tag 的 CodeQL、OSV、dependency/license review、SBOM、provenance 结果；
- 至少一次由非实现作者执行的 threat-model walk-through 与结论；
- 真实 Provider/WRITE/Session/Collector 部署的数据流和最小权限审查；
- prompt injection → unauthorized WRITE、approval replay、response-loss、Session tenant mix-up、
  telemetry leakage、dependency compromise 六类演练记录；
- digest-pinned OCI command boundary 的真实 engine flag/uid/mount/network/rootfs/resource/credential/
  termination conformance，覆盖所声明的 Podman/Docker、native Linux/rootless/rootful 平台，
  并完成健康基线、resolved-candidate、多任务上游交叉复现与恶意仓库演练；
  evaluator 源码直跑仅限独立许可复核后的隔离研究环境；
- Critical/High 未解决问题为零；Medium 必须有 owner、期限和明确风险接受；
- [运维与事件响应手册](OPERATIONS_RUNBOOK.zh.md) 的 tabletop 记录。

发布时应将每一项验证结果与候选版本关联，保留失败、跳过和未覆盖的平台。
实现存在、文档齐备或一次受控试验均不能替代上述安全门禁。
