# Longo 运维与事件响应手册

[English](OPERATIONS_RUNBOOK.md) | 简体中文

生产接入方需在自己的部署环境中演练以下故障处置流程，并验证恢复结果。

## 1. 运行责任边界

Longo 是嵌入式库，不拥有中心服务、Pager、SIEM、数据库、Provider、Collector
或业务 Effect。应用必须指定以下角色；同一人可以兼任，但不得无人负责：

| 角色 | 责任 |
|---|---|
| Incident Commander | 定级、停止线、协调、时间线和解除事件 |
| Runtime Owner | Agent/Event/Session/Durable 诊断与版本判断 |
| Effect Owner | 外部 WRITE truth、幂等键、reconcile/compensation 决策 |
| Security Owner | 凭据、数据暴露、供应链、取证和披露 |
| Communications Owner | 用户/维护者通知、status/issue/advisory 文本 |

没有 Effect Owner 或无法查询外部业务真相时，不得自动恢复 `TOOL_OUTCOME_UNKNOWN`。

### 1.1 企业正式处理入口

已有 Managed 服务通过 `ManagedAgentService.operations(...)` 借用原域的 operator/recovery，按[接入与操作指南](DURABLE_OPERATIONS.zh.md)挂载到现有登录、网关、资源权限和审计系统。页面提供原 Run、待处理事项、时间线、原调用检查及原业务结果核验；默认 Service Main 不自动开放这条管理路由。

处理人应先核对原运行与业务资源，再用原版本查询器查证目标凭证。未知、查不到、查询异常与冲突都不能据此执行新 WRITE。已知结果进入原 Effect resolution；业务 REJECTED 可以对应 Tool SUCCEEDED，原 Run CANCELLED 也可在保持取消的同时结清晚到结果。HTTP 响应丢失时保留同一核验请求；后续一次 NOT_ATTEMPTED 不会消除此前的提交不确定性。

状态查看、原载荷检查与结果核验分别授权。权限变化后页面清除已披露正文；业务历史与模型预览同样经过原资源的当前披露门。模型预览暂不可读或流关闭不代表 Turn 终止，事故判断仍引用原 Run、Turn、Effect 和真实业务凭证。

## 2. 必须采集但不得过度采集

最低运行证据：

- artifact version/commit、Agent ID/version、Run/Turn/ToolCall correlation ID；
- terminal `RunTermination`、event code/sequence/time；
- model/tool/approval/run duration 与有限 outcome；
- Session namespace/version、Durable process/occurrence/effect/trigger identity；
- Provider/Tool/DB/Collector 的状态与 request ID，仅存供应商安全允许的标识；
- 配置/manifest/attestation digest 和发布 SBOM/provenance。

禁止为了排障默认记录 prompt、completion、reasoning、Tool arguments/result、approval reason、
凭据或完整 request metadata。临时提高日志级别必须由 Incident Commander + Security Owner
批准，限定 Run/时间/保留期，并在事件后删除或归档到受控证据库。

事件时间线、OTel trace、Session、attestation 和外部 Effect journal 是五种不同事实；
诊断必须明确引用哪一种，不能拿“trace 有 success”证明数据库已提交。

## 3. 告警合同

阈值是 RC 初始值，必须用真实基线校准；`*_OUTCOME_UNKNOWN` 的零容忍是正确性停止线，
不是需要调大的噪声阈值。

| 信号 | 初始条件 | 级别 | 首要动作 |
|---|---|---|---|
| `tool` outcome=`outcome_unknown` | 任意 1 次 | SEV-1 | 停止同 effect/key 的自动写；查询外部 truth；只走 reconcile |
| `model` outcome=`outcome_unknown` | 5 分钟任意 1 次且涉及严格账单/决策 | SEV-2 | 保留 Provider request ID；禁止盲 retry；确认费用/响应 |
| `session.append-outcome-unknown` | 任意 1 次 | SEV-2 | 暂停同 Session 新写；reload/version resolve；不得猜测未提交 |
| `approval` expired/interrupted | 5 分钟超过基线 3 倍 | SEV-2 | 检查 identity service、Outbox/Trigger、deadline 与时钟 |
| Run failed ratio | 5 分钟 >5% 且至少 20 runs | SEV-2 | 按 termination 分组；检查 Provider/DB/Tool 依赖 |
| capacity/budget failure | 5 分钟 >1% | SEV-2 | 拒绝扩容前先识别攻击、配置漂移或负载变化 |
| duplicate committed WRITE | 任意 1 次 | SEV-0 | 立即停止相关写路径；冻结证据；业务补救与安全响应 |
| unknown-as-success | 任意 1 次 | SEV-0 | 停止发布/流量；视为 Runtime correctness breach |
| telemetry sensitive-data match | 任意 1 次 | SEV-1 | 停止 exporter/访问；轮换泄漏凭据；界定留存和接收方 |
| audit/hash/provenance validation failure | 任意 1 次 | SEV-1 | 隔离 artifact/记录；禁止发布和自动恢复 |
| OSV/CodeQL Critical/High | 任意未处置 | SEV-1 release blocker | 判断可达性、修复/缓解、发布 advisory |

低基数 metric 名称和属性见 [OpenTelemetry 运行契约](OPENTELEMETRY.zh.md)。Session、budget、
audit 等细分类来自 domain event/attestation 或应用自己的安全事件管道，不能通过给 metric
增加 Run/Tool/error code 等无界标签解决。

## 4. 事件分级

- **SEV-0 / Safety breach**：已证实重复外部写、越权写、unknown-as-success、跨租户数据
  混淆或发布制品被篡改。立即停止相关能力和发布。
- **SEV-1 / Critical uncertainty or exposure**：WRITE truth 不明、敏感数据泄漏、approval
  伪造/重放、审计/provenance 失败、Critical/High 可利用漏洞。
- **SEV-2 / Major degradation**：Provider/Session/approval 大面积异常、失败率/延迟/容量显著
  超基线，但尚未证明越权或错误提交。
- **SEV-3 / Limited degradation**：单租户/单配置可绕行问题，无数据/Effect 完整性风险。

不确定是否存在外部写或数据暴露时按更高级别处理，直到证据降级。

## 5. 前 15 分钟

1. 创建 incident ID，记录 UTC/本地开始时间、发现者、artifact commit/version 和当前状态；
2. 指定 Incident Commander 与 Effect/Security Owner；
3. 冻结自动发布、危险 Tool 和同一 idempotency/concurrency key 的重试；
4. 保存 domain event（含 sequence）、Run/Turn snapshot、Session version、Durable effect/trigger、
   外部系统 request/transaction ID、OTel trace ID 和相关 SBOM/provenance；
5. 不修改原始 Session/audit/journal，不在原文件上“修复”损坏；
6. 确认是否涉及凭据、个人数据、跨租户或外部 WRITE，必要时轮换/撤销凭据；
7. 选择下列 playbook，所有假设都标记为“已证明/未知”。

## 6. 场景 Playbook

### 6.1 Tool/Provider outcome unknown

已装配 Durable Host 的应用可使用[原业务结果核验入口](DURABLE_OPERATIONS.zh.md)，把当前企业身份、原 Run/业务资源权限、原版本凭证查询和现有审计出口接到同一 Longo/CF 恢复链。该入口只结清已核实的原 Tool 结果；客户端不能提交 actor、结果或 proof，未知和冲突不授权重新派发。取消后仍可核实先前已经发生的业务事实，核验不会重新打开已取消 Run。Provider 模型结果需遵循其独立原操作/费用合同，不能套用 Tool 证明。

1. 以 Run/Turn/ToolCall/effect key 定位一次 dispatch，不重新提交；
2. 从目标业务系统按 idempotency key/provider request ID 查询可独立核验的提交事实；
3. 只有明确 `NOT_COMMITTED` 才允许由业务策略决定重试；
4. `COMMITTED` 只补录/reconcile，不再次执行；
5. 仍为 `UNKNOWN` 时保持冻结并人工审查，不能用 timeout/exception 推断失败。

### 6.2 Duplicate/unauthorized WRITE

1. SEV-0，禁用 Tool/capability/Agent version；
2. 保存 policy/approval exact payload、manifest/turn snapshot、Effect journal 和业务记录；
3. 判断是 idempotency key、并发、replay、approval 或外部系统合同破坏；
4. compensation 只由 Effect Owner 执行，Runtime 不自动“反向调用”；
5. 加负面回归与 crash-window proof 后才能恢复。

### 6.3 Session commit/tenant uncertainty

1. 停止同 namespace+SessionId 的 append；
2. 新连接 repeatable-read reload，检查 current version 和完整 transcript；
3. 预期 batch 已存在则按成功 resolution；不存在且 current version 仍等于原 expectedVersion
   才可重试原 batch；version 已被其他数据推进则进入冲突处理；不能根据“断连发生在 commit
   调用前/后”的本地观测猜测数据库结果；
4. 损坏、角色/ID/closure 异常时隔离，不自动截断或跳过；
5. 检查 DataSource routing、DB role/TLS、migration version 和 namespace 配置。

### 6.4 Sensitive telemetry/session exposure

1. 停止相关 exporter/sink 和访问，不销毁取证副本；
2. 确认内容、Run、租户、接收 backend、保留/备份范围；
3. 轮换所有可能出现的凭据和 token；
4. 检查是否绕过 allowlist、custom adapter 是否复制 attributes、名称是否编码个人数据；
5. 修复后用恶意语料扫描 span/event/metric/log/session/audit 全面回归。

### 6.5 Supply-chain/release compromise

1. 暂停受影响版本的下载与发布，核验 Git 标签、SHA256SUMS 和 SBOM。对[发布策略](../../SECURITY.zh.md#开发和发布检查)要求提供 OIDC 构建证明的版本，同时核验证明。
2. 对照 pinned action/dependency commit 和构建日志，确定首次受影响版本；
3. 撤销发布 token/签名密钥/仓库 credential；
4. 发布 GitHub Security Advisory，说明受影响/修复版本与可验证指标；
5. 从受信 commit 重新构建、比较制品并产生新 provenance。

### 6.6 PostgreSQL Session schema bootstrap failure

1. 停止 migration job，不让实例自动反复执行；当前全新安装只允许完整初始 V1，runtime 不自动改库；
2. 保存 Flyway history、数据库版本、schema/constraint 定义、`pg_stat_activity`、`pg_locks` 与完整错误；
3. 如果目标不是空库，先确认它是否来自相同公开 artifact；不得用 `clean()`、手工改 checksum 或盲删数据
   把未知数据库伪装成新安装；
4. 空的隔离目标可以废弃后重建；有数据的目标必须保持只读、备份并由 data owner 判定恢复方案；
5. 首个公开版本之后任何 schema 变化都必须新增 migration 并提供单独升级/回滚证据，不得修改已发布 V1。
   完整边界见 [PostgreSQL Session 运行契约](POSTGRES_SESSION.zh.md)。

### 6.7 PostgreSQL Session backup recovery

1. 不在原库上原地恢复；创建访问策略等价的隔离目标库，记录 source commit、数据库版本、
   migration history、备份时间、校验值和恢复工具版本；
2. 备份文件按生产数据同级保护，使用组织 KMS/访问审计；测试脚本只验证逻辑格式，不提供或
   冒充加密、保留策略与异地复制；
3. 使用同 major 的受控 `pg_restore --single-transaction --exit-on-error`，owner/privilege 由目标
   环境显式重建，任何错误都废弃目标库而不是跳过失败对象；
4. 切流前验证 Flyway history、当前命名唯一约束、Session 字段精度、namespace 隔离，并通过
   adapter 完成 load + append smoke；同时校验备份时间点之后的业务数据差额；
5. 生产演练必须另行记录 RPO/RTO、WAL/PITR、连接切换、旧 writer fencing、回退方向和 owner
   签字。本仓库的逻辑备份探针只提供最小正确性基线，不能替代这些基础设施证据。

### 6.8 PostgreSQL Session failover and PITR

1. failover 前记录 primary flush LSN、standby receive/replay LSN、复制延迟和最后可证明 commit；自动
   选主也必须给出同等证据，不能把“实例健康”当作数据已追平；
2. 在任何写流量指向新 primary 前先 fence 旧 primary，确认 promoted timeline 已变化、数据库不再
   recovery，再通过 `PostgresRecoveryProbe` 验证 Flyway/index、完整 Session load 与 append；
3. 切换 endpoint/DNS/proxy 后按 UNKNOWN 契约 reload 所有切换窗口内 append，不能因连接错误直接
   重试；同时观察连接池淘汰、只读错误、冲突、复制 slot/WAL 积压和旧 writer；
4. PITR 必须从已用 `pg_verifybackup` 校验的 base backup 开始，证明从 backup 起点到 recovery target
   的 WAL 连续且受 KMS/保留策略保护；先恢复到隔离实例，使用 named target/LSN/time 明确停止点，
   验证目标后数据确实不存在后才考虑切流；
5. failback 使用重新 base backup 或经过验证的 `pg_rewind` 流程，保留 timeline history；任何 rewind
   失败都废弃 target 并重新初始化，不能启动可能分叉的旧 primary；
6. 仓库 physical-recovery gate 只证明单机异步 standby 与 named-target PITR 的 PostgreSQL/Session
   语义，不证明托管控制面、跨 AZ/region、同步复制、endpoint 切换或生产 RPO/RTO。

### 6.9 Persistent audit write/validation failure

1. 任一 I/O、path identity、size、hash-chain 或 partial-tail failure 都立即停止该 runner 的新
   Run；不要尝试复用 poisoned writer，也不能因为 Provider 尚未 dispatch 就删除故障证据；
2. 记录 volume/filesystem/device、mount options、quota、free inode/bytes、kernel/storage event、
   文件 owner/ACL、最后成功 sequence 和故障时间；文件本身可能含可关联 ID，按生产数据保护；
3. I/O failure 允许底层留下零字节、半条或一条完整 record。先只读复制故障文件并计算 digest；
   在隔离位置验证完整链。半条尾记录不得由应用自动 truncate，完整尾记录也不能反推其对应
   Provider 已 dispatch；
4. 恢复容量/设备后使用一个不存在的新路径启动新 runner，在外部资产清单记录故障文件 digest、
   最后可验证 record digest、新链 genesis、incident ID 和批准人；原文件进入 immutable archive；
5. 只有磁盘告警、quota/rotation、archive 回取与链校验都恢复，且重新执行受限卷 ENOSPC/crash
   gate 后才能恢复流量。仓库的 `Runtime.halt` 只证明进程 crash，不证明硬件/云盘掉电；本机
   HFS+/tmpfs 与跨文件系统 copy 也不证明对象存储 immutability、KMS、保留或跨区域恢复。

### 6.10 OCI command removal/creation uncertainty

1. 任一 `code.command-dispatch-outcome-unknown`、`code.command-*-outcome-unknown` 或
   container removal 未验证都暂停该 workspace 的新 command；Host Provider 可以停止，但不要删除
   workspace、artifact control directory 或 runtime 日志；
2. 记录 Product Host commit、runtime absolute path/client SHA、engine/context/version、image digest、
   platform、workspace digest、Run/Turn/ToolCall 和 incident ID；Provider credential 不进入诊断命令；
3. 只列出 label 精确等于 `io.github.ohyusu.longo.boundary=command` 的容器，再按唯一
   `longo-<uuid>` 名称逐项核对创建时间、image digest、mount 与状态。不要运行全局
   `system prune`，也不要删除无关容器；
4. 保存必要的 inspect/log 证据后，对精确目标执行 `docker|podman rm --force <name>`；只有 exit 0 才
   记录为已清理。daemon/context 不可达或删除失败时保持 UNKNOWN，并由容器平台 owner 恢复控制面；
5. host crash 后的 label sweep 当前不是产品自动恢复功能。完成真实 engine/恶意 repo 复现、验证无
   Provider credential 泄漏、补回归并确认同 label 无残留后，才恢复无人值守 command。

## 7. 恢复与关闭条件

恢复前必须同时满足：

- 外部 Effect、Session 和数据暴露状态已由目标系统与独立证据核实，不再是推测；
- root cause 与触发条件可复现，修复包含负面测试或故障注入；
- 所有受影响凭据/approval token/artifact 已轮换、撤销或隔离；
- backlog、Outbox、Trigger、Session conflict 和 exporter queue 已安全处理；
- 告警恢复且至少经过一个观察窗口；
- Incident Commander、Runtime Owner、Effect/Security Owner共同签字。

关闭后 5 个工作日内形成 blameless review：时间线、影响、检测缺口、root cause、为何现有
不变量/测试未阻止、修复 owner/期限、是否需要 CVE/advisory、文档与兼容性变化。

## 8. 发布支持目标

在没有商业支持合同前，以下是开源维护目标而非法律 SLA：

- private vulnerability report：3 个工作日内确认，7 个工作日内完成初次定级；
- 已证实 Critical：目标 7 天内提供修复或明确缓解；High：目标 30 天；
- 只支持最新 minor 的普通修复；安全 backport 范围在首个 1.0 RC 前根据设计伙伴确定；
- 每个 RC 必须完成一次 TM-04、TM-05、TM-06、TM-09、TM-10、TM-17 tabletop；
- 没有值班 owner、告警接收方和数据保留策略的部署不满足 1.0 production gate。

CISA 的运行建议强调集中、保护和监控日志，并指定危机响应角色；本项目提供开放事件和
OTel 投影，但不会把宿主的 SIEM、Pager 和责任人隐藏进一个“自动运维”抽象。
