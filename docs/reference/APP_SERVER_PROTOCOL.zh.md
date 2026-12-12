# Longo App Server Alpha 协议契约

[English](APP_SERVER_PROTOCOL.md) | 简体中文

> 状态：**Incubating / 不发布**\
> 版本：wire protocol `2`\
> 适用范围：第一方 Coding Agent 客户端与宿主之间的 App Protocol 边界，由 stdio 或 WebSocket transport 承载。\
> 非目标：通用 RPC 框架、MCP/A2A 替代品、多租户服务、Durable Session Server 或 OS sandbox。

App Protocol 2 的 `session/workspaceReadiness` 返回必填字段 `preparationFailure`，为空数组或仅含一项。`WAITING_FOR_CAPACITY` 表示主机已保留创建请求，正在等待工作区准备名额。名额空出后，主机会重新处理原请求。请刷新状态，等到 `READY` 再提交。排队期间没有失败的工作进程记录。只有 `NOT_READY` 可以包含已核实的本次准备失败，记录原 `operationId` 和 `attemptId`，原因限于 `VOLUME_SPACE_BUDGET_EXCEEDED` 或 `PREPARATION_FAILED`。它不表示会话已经结束，不允许据此重试，也不代表所有准备失败都能观察到。`initialize` 请求版本不匹配时返回 `VERSION_MISMATCH`。命令意图、WebSocket 传输和 Desktop 启动消息分别管理版本。

## 1. 产品边界

`api + core` 仍是默认的轻量嵌入式 Runtime。App Server 只是第一方客户端边缘：

```text
first-party client
    │ strict JSONL / protocol v2
    ▼
App Server ── projection/control ──► CodeAgentService ──► AgentRunner
                                             │                 │
                                             ▼                 ▼
                                      Code evidence       Runtime truth
```

宿主通过 `CodeProductHost` 提供模型、策略、会话、工作区、执行后端及资源生命周期。`LongoAppServerMain` 从系统属性选择宿主类，或通过 `ServiceLoader<CodeProductHost>` 加载唯一实现；实现缺失或存在多个时，在协议启动前拒绝。服务端不扫描任意 classpath 或加载插件，不重复实现 Agent 执行、工具、会话和事件状态。跨语言测试使用正式启动入口及测试专用宿主，验证实际加载和启动行为。

模块参加默认 Maven 构建和测试，但 `maven.deploy.skip`、Central 与 SBOM 排除规则及 `scripts/release-modules.txt` 将它排除在 0.1 SDK 发布范围之外。Web、Desktop 和 Terminal 分别验证实际候选制品。协议及本地模型测试不能替代在线模型服务、目标平台、签名、公证、长期资源稳定性或独立安全审查。

## 2. 生命周期

```mermaid
stateDiagram-v2
    [*] --> NEW
    NEW --> INITIALIZED: initialize
    INITIALIZED --> INITIALIZED: project/session/product-artifact/workspace/skill read-model methods
    INITIALIZED --> INITIALIZED: run/start ALREADY_COMMITTED reconciliation
    INITIALIZED --> RUNNING: run/start response written
    RUNNING --> TERMINAL: authoritative task-final queued
    RUNNING --> RUNNING: product-artifact/workspace/skill read-model methods
    TERMINAL --> TERMINAL: artifact/read or workspace/diff
    TERMINAL --> TERMINAL: project/session/product-artifact/workspace/skill read-model methods
    TERMINAL --> TERMINAL: run/start ALREADY_COMMITTED reconciliation
    TERMINAL --> RUNNING: next run/start / close old task / open fresh task
    INITIALIZED --> SHUTDOWN: runtime/shutdown
    RUNNING --> SHUTDOWN: runtime/shutdown / disconnect
    TERMINAL --> SHUTDOWN: runtime/shutdown / EOF
    SHUTDOWN --> [*]
```

关键约束：

- `initialize` 必须是第一个被接受的请求；其 response 物理写出后发送
  authoritative `initialized` 事件，版本不匹配直接失败；
- 同一存活 Host 的新 Renderer 使用只读 `runtime/attach` 获取原初始化结果；它不重新协商能力，
  不重复发送 `initialized`，也不重新执行原保留 Run 的恢复；
- 一个 Server 实例只服务一个连接，一个进程最多准入 256 个 `CodeTask`；未声明并发 Run 能力时最多一个活跃，声明该能力时最多八个活跃，同一 Session 不得同时有两个活跃 Run；
- 新任务的 `run/start` response **先物理写出**，随后才订阅和投影 Run 事件；
- `run/start` 必须携带客户端在保存任务草稿时生成的稳定 `inputId`。若目标会话已存在同一消息标识的唯一规范 USER 记录，宿主会在打开任务、模型提供方或工作区前核对原准入摘要。完全一致时返回 `ALREADY_COMMITTED` 和历史 `runId`，不创建新的活跃任务。规范提示内容（包括结构化片段和附件）、intent、审批策略、协作模式、模型配置标识或 metadata 任一变化，均以 `protocol.task-input-id-reused` 拒绝；
- 新任务通过原接纳检查后从 Host 获取 task-owned 资源；若 `open` 或 `runLimits` 返回时已经关闭，归还已取得的资源，不再进入 `start`；
  已经进入 `start` 的调用可能晚返回，其资源仍由原任务 owner 收尾，不能因关闭快照未收录就遗漏清理；
- 每次 `run/start` 必须显式携带 `NORMAL`、`RECOVERY` 或 `DELIVERY_RECOVERY`；普通入场只能从新/空
  Session 或无待验证债务的已完成助手边界继续，中断恢复只能消费 Host 新建且尚未追加 USER 的 recovery
  branch，待验证交付恢复则要求既有 completed Session、`WORKSPACE` mode 和 Runtime 独立广告的
  `deliveryRecovery` capability；
- terminal 后可读取本次结果公开的 diff/artifact、列出/原子分叉项目 Session、读取安全展示快照或父闭包
  branch family、启动下一任务或 orderly shutdown；
  上一任务的 artifact/diff 查询窗口在下一 `run/start` 开始时关闭；
- EOF、写失败或 shutdown 按原任务合同解绑观察并关闭资源；`survivesTransportClose()` 为真时不把传输关闭变成业务取消，其余未终态 Run 沿原 `cancel` 路径请求停止；
- orderly shutdown 的回执写出后才执行该关闭请求引起的取消或解绑；输出已失败或终止时不再等待该回执。调度器的有界等待不等于整个 `serve()` 或原业务资源清理具有相同的时间上限。

`PLAN` 要求宿主声明 `PLAN_RUNS` 能力，否则 `run/start` 返回 `-32602 / protocol.capability-not-negotiated`。第一方本地宿主在未配置 OCI 时，规划模式不需要本地命令运行器；任何审批策略都不能允许规划任务修改工作区或派发命令。当 `run/start` 选择原生 Windows 主机不支持的本地命令沙箱时，App Server 返回
`-32005 / protocol.invalid-state`。客户端可用生成的 `WINDOWS_LOCAL_SANDBOX_UNAVAILABLE_RPC_CODE`
识别这一情况。其他工作区 I/O 错误沿用原错误码。

## 3. 帧、请求与资源上限

每行必须是一个 strict JSON object，换行是唯一帧边界。Reader 接受 `LF` 和 `CRLF`，一个超限帧会被
完整排空后返回错误，不污染下一帧。

| 事实 | 上限/规则 |
|---|---|
| 单帧 | 1 MiB UTF-8 bytes |
| JSON nesting | 32 |
| JSON token | 100,000 |
| request id | 1–160 chars |
| retained legacy request identities | 共 4,096 个。普通请求可用 3,840 个，观察和重连可再用 128 个，最后 128 个保留给控制请求。`read_` 命名空间的 `terminal/read` 游标查询除外 |
| retained replay responses | 4 MiB。响应字节被淘汰后，仍在账本内的身份继续有效 |
| ordinary requests in flight | 32；覆盖排队、调用、等待结果及 Writer 接管前的响应 |
| control requests in flight | 8；`turn/pause`、`turn/resume`、`turn/cancel`、`interaction/respond`、`run/cancel`、`approval/respond`、`question/answer` 共用 |
| writer queue | 128 frames / 4 MiB；满队列最多等待 5 秒 |
| artifact page | 64 KiB decoded bytes |
| Product artifact object | 16 MiB；workspace 总预算 256 MiB，最多 256 个 committed object / 16 个 active upload |
| Product artifact upload chunk | 256 KiB decoded bytes；offset 必须严格顺序推进 |
| Product artifact read page | 64 KiB decoded bytes |
| Product artifact text Context | 单 Step aggregate 2 MiB；作为独立协商预算，不让 Web 先上传必然无法提交的 paste |
| Agent Skill catalog | 最多返回 100 个候选；项目/用户 root 各最多扫描 512 个直接子目录，coverage 不完整必须给出原因 |
| Agent Skill activation | 每个 Product prompt 最多 8 个显式 Skill，instruction aggregate 2 MiB；supporting resource 每次最多读取 64 KiB |
| diff page | 256 entries |
| project/list | 最多 32 个项目；每个项目最多 12 个任务预览；当前工作区固定第一项 |
| pending approvals | 1,024 |
| Runs | 每进程最多 256；Host 声明 1–8 个并发 Run；每个 Run 独占 task-owned 资源 |
| Session lineage | 最多 512 条；所选 Session 的完整祖先路径必须可容纳，结果 root-first 且 parent-before-child |
| retained Session inputs | 每个 Session 最多投影 1,024 条可操作输入；revision 必须为正数，完整正文通过独立精确读取获得 |
| exact approval arguments | 512 KiB UTF-8 bytes 且不超过 262,144 UTF-16 chars |
| final value chunk | 48 Ki UTF-16 chars，不切断 surrogate pair |

请求采用 JSON-RPC-shaped envelope：`jsonrpc` 固定为 `2.0`，`id` 为非空 opaque 字符串，校验长度但
逐字保留、绝不 trim/normalize；除 `initialize` 外，`method` 使用 `namespace/name`；`params` 必须是对象。未知字段、重复 JSON key、
未知 method、缺字段和非法 enum 均 fail closed。

产品 Host 方法使用有界连接账本：同一 `id`、method 与 canonical params 的重复请求精确重放已保留
response；同一 `id` 的不同内容返回 `protocol.request-id-reused`；response bytes 因预算被淘汰后返回
`protocol.duplicate-not-replayable`，前提是账本仍保留该请求身份。容量紧张时，账本可回收已完成的可重复读取请求，例如 `runtime/snapshot`、`runtime/list` 和 `session/list`。每次轮询应使用新 ID。产生效果的请求身份与未完成的读取仍保留。没有可用名额时拒绝新身份。

原生 Session/Turn/Interaction 方法沿原 authority 处理，其业务幂等由原 `CommandKey` 与完整 intent
负责，不使用连接 response cache 替代 authority 复查。所有异步请求共享连接内的在途关联检查：
在原响应交给唯一 Writer 入队前，同 `id` 的不同 method/params 会在调用 authority 前被拒绝；
canonical 内容完全相同的重发合并为原在途请求，只调用一次 authority、只发送一个响应。
普通请求与控制请求分别有 32 / 8 个准入额度；唯一 Writer 在队列锁内成功接纳响应时，先通过短交接归还原在途 ID 和额度，再允许该响应对外可见。
该交接只处理传输接纳，不执行业务 I/O；物理 flush 与原 post-write 动作仍由 Writer 独立管理。原生方法之后可重新观察 authority，不能把已入队响应当作业务提交或已交付证明。
客户端应为每次 offer/显式 retry 使用新的 RPC id，并保留原 `CommandKey` 与完整方法/参数；
第一方 TypeScript client 的 `request()` 已按此生成新 id。

## 4. 方法

| Method | Lifecycle | 语义 |
|---|---|---|
| `initialize` | NEW | 协议版本与客户端 capability 协商；随后发 `initialized` |
| `runtime/attach` | INITIALIZED | 空参数；等待原初始化发布与原保留 Run 恢复结束后，返回首次冻结的 `InitializeResult`；不重新协商或重置请求身份 |
| `runtime/list` | INITIALIZED | 读取当前仍保留投影的 Run 清单，供接入时重建成员身份 |
| `runtime/snapshot` | INITIALIZED | 按精确 Run 身份与稳定快照水位读取投影页，随后接续更高水位的实时事件。终态快照在 `complete=false` 时可以只返回一条终态事件，此前历史仍不完整 |
| `session/list` | INITIALIZED/TERMINAL | 按 `archived` 精确选择 active 或 archived 集合，从 Host 读取最多 100 条、按更新时间倒序的持久 Session 摘要、不可变 provider/model/reasoning/output 档案、`COMPLETED/INCOMPLETE` committed-tail，以及最近保留的 `taskOutcome` 产品投影；这些字段供客户端显示 Task/Work Thread，不创建第二套 Task 存储，也不打开 Provider/任务 |
| `session/rename` | INITIALIZED/TERMINAL | 原子更新一条持久 Session 的用户可见任务标题；不改变 transcript、执行档案、证据或任务状态 |
| `session/archive` | INITIALIZED/TERMINAL | 将一条已有 committed history 的 Session 可逆地移入或移出 archived 集合；归档不改写、不移动、不删除 transcript、任务结果和证据，恢复后才能再次进入任务 |
| `session/fork` | INITIALIZED/TERMINAL | 将已完成的最新 tip 或显式 `sourceVersion` 已完成 ASSISTANT 边界重编码到普通目标 package；中断 tip 必须走恢复方法；`INHERIT` 精确继承源档案，`CURRENT` 只改变新分支；不打开 Provider/任务 |
| `session/recover` | INITIALIZED/TERMINAL | 仅从最新 `INCOMPLETE` tip 原子发布 fresh recovery package；返回精确谱系/档案，不打开 Provider/任务。该 target 只有在 head 仍等于复制版本时可用一次 `RECOVERY` 入场 |
| `session/open` | INITIALIZED/RUNNING/TERMINAL | 一次读取首屏任务投影：最近 Timeline 页、当前 Brief、可操作 Input 与同一 transcript `snapshotVersion` 的最新 terminal Evidence；不包含 Diff/Artifact 正文，不打开 Provider/任务。Brief/Input 保留各自 revision，不能被误称为 Session journal 的同一原子版本 |
| `session/transcript` | INITIALIZED/TERMINAL | 在固定 Session 快照上向后读取最多 512 条安全展示记录；只返回 USER 与无 ToolCall 的最终 ASSISTANT，不打开 Provider/任务 |
| `session/lineage` | INITIALIZED/TERMINAL | 读取所选 Session 的精确 root family；结果包含完整所选祖先路径、按 parent-before-child 排序并返回精确 total/truncated；重复身份、断亲、环或请求上限容不下祖先路径时 fail closed；缺失读取不创建状态，也不打开 Provider/任务 |
| `session/input/list` | INITIALIZED/RUNNING/TERMINAL | 从 Harness/Host 的权威输入队列读取当前会话的 `PENDING/CLAIMED/RECONCILING/PAUSED/NOT_APPLIED` 项，不启动任务；已消费和已丢弃的输入不再出现在列表中 |
| `session/input/read` | INITIALIZED/RUNNING/TERMINAL | 按 Session + message identity 精确读取 editor-independent Product prompt；Product Host 保留结构化 part/attachment，仅提供文本读取的 Host 会明确降级为 canonical text 并返回 `structurePreserved=false` |
| `session/input/replace` | INITIALIZED/RUNNING/TERMINAL | 用 `expectedRevision` 原子替换可编辑输入；Product Host 在同一 owner-private 事务中提交结构化 prompt 与 Harness canonical message，冲突返回当前权威项，不做 last-write-wins |
| `session/input/promote` | INITIALIZED/RUNNING/TERMINAL | 仅允许尚未 claim 的 `FOLLOW_UP/PENDING` 原子提升为 `STEERING`；不能把 paused、not-applied 或已消费输入偷渡进当前 Run |
| `session/input/discard` | INITIALIZED/RUNNING/TERMINAL | 仅丢弃仍可编辑或明确未应用的精确输入；返回带新 revision 的 `DISCARDED` 终态 receipt，后续 list 不再出现 |
| `product/artifact/stage` | INITIALIZED/RUNNING/TERMINAL | 将 Browser/Renderer 的有界 chunk 写入 workspace 外 owner-private Product ingress store；首次请求由 Host 签发 upload identity，后续请求必须保持 scope/session/label/media type/size/SHA-256 与精确 offset 不变；完整对象经 digest 与严格文本校验后才原子发布 opaque URI |
| `product/artifact/read` | INITIALIZED/RUNNING/TERMINAL | 按 opaque URI 读取有界页；返回总大小、完整 SHA-256、expiry 与精确 EOF，不授予 workspace 或执行权限 |
| `product/artifact/delete` | INITIALIZED/RUNNING/TERMINAL | 删除尚未提交给 Agent、已从 Composer 移除的 Product object；已被 USER message/Step 引用的 retained object 拒绝删除并交给 expiry/GC，避免运行中 Context 消失；返回精确 deleted receipt，重复删除不伪造成功 |
| `workspace/reference/search` | INITIALIZED/RUNNING/TERMINAL | 在 Java Code capability 的同一 canonical path、`.gitignore` snapshot、coverage 与硬上限下搜索 Composer 文件/目录候选；返回 Java-derived binding identity、`COMPLETE/PARTIAL` 与明确截断原因，不产生 Agent Tool event |
| `workspace/file/preview` | INITIALIZED/RUNNING/TERMINAL | 以 candidate identity + relative path 重新绑定并读取有界 UTF-8 文件窗口；Java 复核 symlink、大小、读取前后身份和 SHA-256，拒绝 binary/NUL/伪造 identity，不把 Browser path 当权限 |
| `skill/catalog/search` | INITIALIZED/RUNNING/TERMINAL | 从 Java Product Host 的明确 project/user roots 搜索 Agent Skills metadata；project 同名覆盖 user，返回 catalog/package digest、scope、resource count、`COMPLETE/PARTIAL` coverage 与 Java-issued reference identity，不把 Skill body 或宿主路径发给 Browser，也不打开 Provider/任务 |
| `run/start` | INITIALIZED/TERMINAL | 以稳定 `inputId`、必填 `NORMAL/RECOVERY/DELIVERY_RECOVERY` 意图和显式 `REQUEST_APPROVAL/AUTO_REVIEW/FULL_ACCESS` 权限策略提交任务；Product Host 先按目标 Session 的 exact canonical USER occurrence 对账，精确一致返回 `ALREADY_COMMITTED`，identity 绑定漂移拒绝；否则在模型构造前校验 committed tail、Host-issued recovery purpose、一次性 head equality 与 workspace 租约，关闭旧 terminal task 后打开全新任务并返回 `STARTED`；只有 `STARTED` 启动事件投影 |
| `run/cancel` | RUNNING | 线性化提交 cooperative abort |
| `run/steer` | RUNNING | 以客户端稳定 `inputId` 提交当前安全边界 steering；同 Run、同 canonical prompt、同 identity 的重试幂等返回当前权威 placement，identity 绑定漂移则 fail closed |
| `run/followUp` | RUNNING | 以客户端稳定 `inputId` 提交当前 Run 的 follow-up；采用与 steer 相同的有界幂等与冲突语义 |
| `approval/respond` | RUNNING | 对 exact pending ToolCall 给出 `ONCE/SESSION/PROJECT` audited decision；复用 scope 只能接受该请求携带的 Runtime offer |
| `approval/grant/list` | INITIALIZED/TERMINAL | 列出指定逻辑 Session 的 process-local grant 与当前 canonical workspace 的持久 grant；不读 Session Store，不打开任务 |
| `approval/grant/revoke` | INITIALIZED/TERMINAL | 按 Runtime-issued opaque scope 精确撤销一个授权并返回 echo receipt |
| `artifact/read` | TERMINAL | 读取 terminal outcome 已公开的 opaque artifact range |
| `workspace/diff` | TERMINAL | 读取终态变更页。游标为零时省略 `snapshotId`，后续每页携带首次返回的 `snapshotId` 和上一页的 `nextCursor` |
| `runtime/shutdown` | INITIALIZED/RUNNING/TERMINAL | response 写出后停止进程生命周期 |

唯一 server notification 是 `run/event`。`sequence` 与 `eventId` 唯一性在 process-scope（当前仅
`initialized`）和每个 `runId` scope 内分别校验；sequence 从 1 严格递增，不能把 Runtime 与 Run 序号
拼成单一全局序列。`runId` 在进程内不得复用；事件入队由同一
锁串行化，writer FIFO 保持物理写顺序。`authoritative=false` 的 delta/progress 只用于体验；客户端必须以
authoritative marker、terminal `CodeRunOutcome` 和 digest 为准。

待处理输入的 `accepted`、`claimed` 与 `consumed` 是三个不同事实。`run/steer` / `run/followUp` 要求客户端
在持久化草稿时生成与内容绑定的 `inputId`，Runtime 线性化接受后原样返回该 message identity；响应丢失后，
同一 Run、同一 canonical prompt、同一 identity 的重试不会重复入队，若 identity 已绑定到不同内容或 Run，则以
`protocol.session-input-id-reused` 拒绝。幂等记忆受 Product inbox 审计压缩边界约束，用于覆盖正常重连/重试，
不是无限期全局去重账本。`consumed` 只有当该 identity 已经因果追加到 canonical
Session 后成立。Stop/进程退出时，未消费 follow-up 变为 `PAUSED`，未应用 steer 变为 `NOT_APPLIED`；重启
时 Host 用 Session occurrence 对账 `RECONCILING`，不能由 Browser 是否收到 response 猜测。Renderer 在权威
receipt 前保留 Composer 草稿，所有编辑、提升和丢弃都携带 revision；恢复到 Composer 必须先持久化新草稿，
再丢弃原 retained item，以最多产生可见重复而不丢失用户输入。对于结构化 Product prompt，控制事件中的 `preview` 展示用户提交的文字（包括引用和附件的标签），而不是解析后发送给模型的上下文。Runtime 将其限制在 1,024 个 Unicode 码点内，并单独标记是否截断。编辑成功后，后续控制事件使用更新后的预览；读取保留的完整 prompt 应使用 `session/input/read`，而不是根据事件重建。

初始任务与运行中 control 共用“稳定输入身份、权威 receipt 前不清草稿”的产品规则，但不共用同一去重账本。
`run/start.inputId` 最终成为规范会话中的 USER 消息标识。响应丢失后，客户端以完全相同的 `inputId`、会话、提示内容、intent、approval policy、`collaborationMode`、`modelProfileId` 和 metadata 重试。Host 只在该 Session 的有界 canonical transcript 中找到唯一 exact
occurrence 时返回 `ALREADY_COMMITTED`，并回传原 `runId`；不存在则按正常 admission 启动，存在但绑定不一致
则拒绝。这个保证是 **Session-scoped、bounded reconciliation**，不是跨所有 Session、跨任意保留期的全局
exactly-once，也不表示 Provider/Tool effect 可以依靠 `run/start` 去重。

权限策略决定哪些工具调用需要审批。`REQUEST_APPROVAL` 对每次具体的文件编辑或命令请求审批。`AUTO_REVIEW` 允许满足哈希前置条件的工作区内结构化编辑，例如 `apply_patch/write_file`，但命令和影响未知的修改仍需审批。`FULL_ACCESS` 不弹出审批窗口，使用 Host 配置的完整权限。

审批与命令隔离是两件事。对于未显式配置 OCI 的编码任务，本地 Product Host 为 `REQUEST_APPROVAL` 和 `AUTO_REVIEW` 选择操作系统沙箱，为 `FULL_ACCESS` 选择不受隔离的宿主进程。规划模式禁用命令派发，不受审批策略选择影响。平台要求见[产品宿主](PRODUCT_HOST.zh.md)。客户端不能在任务运行中修改策略，当前选择只对后续 Run 生效。

### 4.1 Git 交付与已有收据

新提交必须使用 `delivery/git/preview` 返回的 `READY` 预览及其非空 `previewDigest`；
Host 在写入前复核精确 HEAD、tree 和预览摘要。已有提交的 `ALREADY_COMMITTED` 预览没有新的
预览摘要。客户端显式继续其 Worktree 交付时，使用收据原有的 `operationId/sessionId/runId`，
将收据的 `parentOid/treeOid/message` 原样填入请求对应字段，并显式传入空 `previewDigest`。

空摘要仅允许查找该精确 retained operation receipt。`delivery/git/commit` 与
`delivery/git/reconcile` 都必须在精确收据不存在时返回已知 `NOT_COMMITTED`，不得回退到同一 Run
的其他 operation，也不得以空摘要发起新提交。已有收据分支以 Host 从 Git 重新读取的 canonical
receipt 为依据；请求中的 HEAD、tree 和 message 不构成再次提交的授权。Worktree 交付仍由 Host
复核其 workspace owner、原始基线、当前分支及文件状态。

提交更新预览中显示的本地分支，并校验该分支的原 OID。即使用户在写入前切换到指向同一 OID 的另一分支，
收据仍属于预览中的分支。按原 `operationId` 恢复时，Host 先在当前 HEAD 最近的 256 个提交中查找，
再检查其他本地分支可达、且不属于当前 HEAD 历史的最近 256 个提交。仅由 tag、远端跟踪引用或悬空对象
保留的提交不进入第二次查找。携带原预览摘要核对时，超出可查范围的操作可能返回 `UNKNOWN`。

源提交收据证明分支更新已完成。Host 随后尝试同步原 checkout 的暂存区，并保留用户独立暂存的内容。
若 Host 在两步之间退出，只读核对可返回原收据，暂存区仍可能保存提交前的版本。
Original Session 在继续目标交付前，会核对收据的操作号、父提交、树和提交消息。
若同一 Run 的已有收据与原请求冲突，返回 `STALE` 和 `git.original-delivery-conflict`，目标验证保持原状。
在支持的 POSIX 工作区中，受管检出按文件类型和进程的创建掩码创建文件。以常见的 `umask 0022`
为例，普通文件通常为 `0644`，可执行文件通常为 `0755`。受管仓库根目录保持 `0700`。
Agent 准备新建普通文件时记录实际采样的创建权限，替换已有文件时沿用原权限。恢复已准备的写入时沿用原记录。

首次向原工作区派发交付前，Host 持有两个工作区的写锁，重新核对受管工作区与原始验证记录中的摘要。
若源提交已生成、受管文件随后又发生字节或权限变化，操作返回 `git.reviewed-workspace-mismatch`，保留源提交收据。
目标 worker 在覆盖或新建普通文件前，还会核对受评审的权限及目标目录的创建行为。
例如，若已存在的目标文件被收紧为 `0600`，当前检出会将它改为 `0644`，交付会停下，
`targetHandoff.reasonCode` 返回 `git.target-file-permissions-mismatch`。源提交收据仍可核对。
Git 树没有单独的重命名记录，比较两棵树时只看到旧路径消失和新路径出现。若一次交付同时删除权限特殊的普通文件并新增文件，
而新增文件可能放宽原有权限，Host 也会停止交付。
显式交付会在目标路径的父目录检查创建权限，使用的空临时项会被清理。若无法确认清理结果，
目标交付状态为 `UNKNOWN`。预览与只读核对不会执行这项探测。
目标验证命令启动前还会核对整个受评审工作区的路径、内容和 POSIX 权限。发现差异时可返回
`git.target-workspace-drift`。

`delivery/git/reconcile` 只核对原操作，不发起提交或 Worktree fast-forward。“应用到本地”是用户
显式调用 `delivery/git/commit` 的交付动作，不能接到只读核对入口。响应丢失不能证明 Git 未发生变化。

Push 回执关联原预览的远端、端点、分支引用和提交。派发时，远端分支必须仍指向预览看到的 OID；
预览看到分支尚不存在时，只允许创建。若分支原已存在，Host 还须证明此次更新为快进。重投已经成功的请求时，
`previousRemoteOid` 仍取原预览值；`observedAt` 记录本次观察时间。只读核对可以在本地
切换分支后确认原远端引用。另一个远端即使含有相同提交，也不能确认原操作。

Pull Request 使用 Push 回执中实际发布的远端分支作为源分支。例如本地 `main` 发布到
`refs/heads/review/topic` 时，PR 的源分支为 `review/topic`。预览会展示该源分支已有的开放 PR。原创建请求的确认还需匹配原仓库、基础分支、
源分支、提交及预览时已见的最大 PR 编号。若有多条更新的 PR 同时匹配，原成功创建命令
返回的 URL 可以指明其中一条；只读恢复缺少该证据时返回 `UNKNOWN`。

## 5. 最终输出与 Coding task truth

Runtime 的 `AgentResult.COMPLETED` 只表示 loop 接受了最终模型响应。App Server 的 task-final 来自
`CodeRunOutcome`，可为 `COMPLETED`、`ANSWERED`、`PARTIAL`、`UNKNOWN` 或 `FAILED`，并携带：

- Runtime termination 与 product reason；
- final text 的 SHA-256、字符数和 chunk 数；
- 可选结构化输出的完整 chunk + digest；
- 真实 change count、evidence 截断；
- verification relation、scope/current digest binding 和 admission；
- backend/security capability facts；
- opaque artifact evidence；
- Runtime 累计 `usage`：input/output token 与 cost 均为无损十进制字符串，并分别携带
  `reported` 事实和三者共同决定的 `complete`。

完整文本先发多个 `assistant/final-chunk`，再发 authoritative `assistant/final` marker；结构化输出
同理。最后才发 `run/completed` 或 `run/failed`。客户端按 `index` 拼接并验证 `compileflow.exact-text.v1`
SHA-256，不能把 stream delta 当作最终内容。`eventProjectionComplete=false` 表示 Runtime 事件流未干净闭合，即使
产品 outcome 本身仍可投影。终态 chunk 采用物理写完成后的单帧链式推进，而不是把完整答案一次性塞入
writer queue；4,190,000 字符回归已经覆盖“terminal replay 发生在 writer 线程且总输出超过 4 MiB queue”
的自背压死锁边界。

`compileflow.exact-text.v1` 对完整拼接文本选择唯一编码：若所有 UTF-16 代理项都组成合法配对，摘要输入为
标准 UTF-8 bytes；只要存在一个孤立代理项，摘要输入就是单字节 `0xFF`，随后是全文每个 UTF-16 code unit
的两个 big-endian 字节，不添加 BOM 或长度前缀。`0xFF` 不会出现在合法 UTF-8 中，因此两个编码域互不混淆。
编码前不替换、trim 或 normalize 文本；普通问号、U+FFFD 与不同孤立代理项保持不同摘要。算法选择发生在
完整值上，不能逐 chunk 分别选择编码。`assistant/final`、`structured/final` 与 live/cold terminal evidence 的
`finalTextSha256` 使用同一算法；JSON 帧本身仍使用 UTF-8，孤立代理项由 JSON escape 精确保留。

`ANSWERED/code.answered` 同样投影为 `run/completed`，但必须是 Runtime `COMPLETED`、零 change/零
truncation、完整当前树且 verification `required=false/relation=NONE`。它表示权威最终回答在无 workspace
交付下闭合，不是 `COMPLETED` 代码交付。Terminal 将通过 chunk digest 的文本标为 `FINAL RESPONSE`，仅在
Delivery Evidence 中显示真正的 verification admission，并对 `ANSWERED` 显示 `NO WORKSPACE CHANGE`。

终态累计用量来自 `AgentResult`，不是客户端对不完整 stream 的猜测。TypeScript client 对字段集合、规范
十进制、reported/complete 关系 fail closed；HarnessBench App Protocol adapter 在
`eventProjectionComplete=true` 时还要求终态 input/output 与逐轮 `assistant/end` 累加完全一致。Provider
没有上报 cost 或 token 时保留已知下界并明确标记不完整，绝不把缺失事实伪装为已验证的零。

每个 `run/start` 都需携带 [RunStartParams](../../product/clients/protocol/generated/app-protocol.ts) 定义的八个字段，包括 `prompt`、`inputId`、`sessionId`、`intent`、`approvalPolicy`、`collaborationMode`、`modelProfileId` 和 `metadata`。普通请求可以直接回答，也可以修改并形成
`COMPLETED` 代码交付；无变更回答以 `ANSWERED/code.answered` 闭合。写操作始终由同一审批策略控制，
恢复请求继续由 Host-issued 一次性 admission 约束。TypeScript/Terminal 独立复核这些关系。

## 6. Exact-call approval、Runtime Session 与 Project grant

`approval/requested` 包含 `approvalId`、policy、expiry、Tool name、Effect 全部恢复语义、完整 bounded
`argumentsJson` 与其 SHA-256，以及可选、身份互异的 Runtime-issued Session/Project grant offer。Terminal 必须对原始
UTF-8 独立重算摘要、解析单一顶层对象并完整可滚动展示；任何摘要漂移、孤立 surrogate 或不可逆终端显示
均在用户决策前 fail closed。若参数不能在协议预算内完整表示，Server 发
`warning/protocol-bound` 并自动拒绝；客户端不能批准截断参数。

`approval/respond` 显式区分 `ONCE/SESSION/PROJECT`，先 claim identity。acknowledgement **物理写出后**才提交
选定的 Project grant；随后先持久化 exact 审批回执，再发送 authoritative resolved 回执，只有该事件
**物理写出后**才向 Runtime 释放决定并继续 Tool admission。acknowledgement 本身不证明授权已完成；容量竞争
可由同一决定路径给出拒绝回执，其他提交或回执持久化失败保持 Tool admission 关闭。相同 approval 不能被第二次 claim。
`SESSION` 只安装当前进程、完整逻辑 Session ID 下的内存授权，shutdown 清空，不写 Session journal/config/workspace，
也不被 new/fork Session 继承。`PROJECT` 使用 workspace 外的 owner-private 运行时状态，绑定 real canonical workspace，
不随 conversation resume/fork 复制，仓库文件不能自授予权限。

审批输入与回执共同使用有界的多行理由：Java request 边界沿既有 `String.trim()` 规则只规范化一次，
规范化后的非空 `reason` 最多 1,024 个 UTF-16 code unit，保留内部 LF 和 TAB、标量 Unicode 与 NBSP；
其他控制字符、格式字符、Unicode 行/段分隔符与孤立 surrogate 在 claim 之前拒绝。SDK 发送前检查同一
canonical 值，live/cold receipt 只校验并保留该原值，不在冷读时重新裁剪或改写人类反馈。

两种复用 lifetime 都只能接受 exact request 携带的 Runtime offer：WRITE `apply_patch` 可匹配绑定边界内后续
patch；其他 Tool 只匹配工具名与完整参数 SHA-256。自动匹配仍发送 authoritative
`approval/auto-approved`、实际 `autoApprovedBy=RUNTIME_SESSION|PROJECT` 及随后 resolved 回执。
`approval/grant/list`/`revoke` 统一检查和精确撤销两类回执；二者都不等价于全局 yolo。

## 7. Artifact 与 diff

Execution evidence 与 Product ingress 是两个不同 lifecycle，不能混用：

- `artifact://<opaque-id>` 只表示 task/workspace execution evidence。Server 仅接受终态结果已广告的
  URI，Code artifact store 在每次 range read 中核验 metadata、identity、完整 digest 与实际返回 page 的
  同一快照；
- `product-artifact://<opaque-id>` 只表示 run 前用户输入。它位于 workspace 外、owner-private，带
  `DRAFT/SESSION/WORKSPACE` scope、quota、expiry 与 SHA-256。Product Prompt resolver 在提交时重新绑定
  attachment metadata、读取并核验完整 bytes，只把 URI+digest provenance 写入标准 USER message；Harness
  通过现有 `ContextContributor` 在每个 Step 从当前权威 conversation 收集 Java-signed USER bindings、按 URI
  去重并有界物化文本；普通 follow-up 不会静默抹掉早先附件。正文不进入 Session、事件流或 Browser domain state；
- 已提交 artifact 标记 retained 且至少续期到 Session retention window，不能再由 draft delete 真删，保证长任务和有界 Session Resume；过期、篡改、NUL、
  非 UTF-8、scope 漂移或超过 2 MiB aggregate Context 都 fail closed。image/binary 可暂存和预览 metadata，
  不能静默进入不支持该内容类型的模型请求。

Diff 来自 terminal `ChangeSet` 的 immutable、path-sorted projection。cursor 必须按返回 entry 数推进，
`-1` 仅表示结束；`truncated=true` 表示源 evidence 不完整，客户端不得把页面误当成完整 workspace。

## 8. Transport 与安全边界

- 背压是 demand-aware：一个 Runtime 事件只有在前一个投影帧物理写出后才 request 下一项；
- final/structured terminal value 同样一次只推进一个已写帧，合法的 4 MiB 级答案不会让 writer 等待
  自己排空队列；
- response 与 causal event 共用一个 writer，避免 response/event 反序；
- output write、post-write transition 失败或满队列持续 5 秒会关闭 transport；原任务按 `survivesTransportClose()` 合同取消或解绑，不能把传输失败一概变成业务取消；
- orderly close 最多等待 5 秒排空；任意 Java `OutputStream` 若永久阻塞，JVM 无法安全强杀，因此该模块
  只面向由单一客户端拥有的 dedicated subprocess，宿主/客户端必须拥有进程级终止；
- 服务端不提供 TLS、远程认证、凭据代理或命令隔离。执行方式由 Host 选择；无人值守使用前参阅[命令执行与恢复](EXECUTION_RELIABILITY.zh.md)；
- 产品请求账本、terminal artifact eligibility 和连接 lifecycle 是 process-local，不提供跨进程业务恢复权威；同 epoch 传输重接遵守下文的原 authority 合同。进程重启后的可恢复性由原 Host/Session 执行合同决定，不能由连接缓存推导；
- 普通 Local Product Session 可识别 committed tail 是否闭合；第一方 Terminal 对中断任务只允许用户确认后的显式分支恢复，并要求先核对 workspace。它不重放未记录 Tool/approval/Provider 中间态。

## 9. 生成与漂移门禁

Java wire records 是唯一事实源：

- `docs/protocol/app-protocol-v2.schema.json`
- `product/clients/protocol/generated/app-protocol.ts`
- `product/clients/protocol/golden/app-protocol-v2-corpus.json`

构建在 `process-classes` 阶段根据已编译的协议记录生成 `app-protocol.sha256`。`AppProtocolSchema.runtimeSha256()` 从定义该类的 JAR 中读取指纹，不在 classpath 上寻找其他制品的摘要。开发阶段的独立 class 文件或缺少该资源的 JAR 直接根据 Schema 计算。内置指纹无效或读取失败时拒绝继续。

产品 Host 另可协商 `productState` 与 `productArtifacts` capability，并通过
`product/state/read` / `product/state/update` 暴露 revision-CAS 的 UI 偏好与
结构化 Composer 草稿。该状态不是 Agent/Session 真相；协议只包含
`ProductPromptPart[]`、attachment metadata 与偏好，永远不包含 Lexical JSON。

`workspaceReferences` 与 `workspaceFilePreview` capability 独立协商；初始化同时给出 preview 的最大 byte/line
预算。两项能力都只是 Product read model：Java Code capability 是 workspace 事实 owner，App Server 只投影
有界 DTO，浏览器不读取本地文件，也不会为浏览行为制造 Tool occurrence、workspace evidence 或新的 Agent truth。

`workspace/reference/searchSession` 的身份只关联可复用的只读观察缓存：缓存仍保留时，重复查询复用同一个
冻结观察；显式 stop 或缓存淘汰后，合法请求可以重新观察。Product Host 最多保留 2 个 workspace catalog，
每个 catalog 最多保留 2 个 search snapshot，按最近使用顺序淘汰。这是最多 4 个可复用 snapshot 的资源策略，
不是 Session、Run 或用户并发上限，也不承诺所有在途查询的总内存恒定。已借出的查询完成后才释放原 snapshot；
已淘汰 catalog 的迟到查询使用 Code 单次搜索，不再恢复该旧缓存。候选 preview 与提交时 resolve 仍由原 Code
能力重核当前 workspace，搜索身份不冻结文件事实，也不成为执行或恢复凭据。

`agentSkills` capability 独立协商，并给出 catalog result、active Skill 和 instruction Context 三项硬上限。
Browser 只提交 Java-issued `skill-ref:<digest>` 与 `skillId`；Product resolver 重新绑定当前包摘要，
只把 `@skill:<name>` marker、manifest digest 与 snapshot binding 写入标准 USER metadata。完整 instruction body
由 Harness `ContextContributor` 在当前 Step 从 owner-private snapshot 物化；模型也可通过只读 `load_skill`
显式渐进激活，再用 `read_skill_resource` 有界读取仍与原包摘要一致的 supporting file。Skill 文本始终是
untrusted Context，`allowed-tools` 只是 advisory metadata，不能授予 Tool、Policy 或 filesystem authority。

维护者在编译模块后运行：

```bash
mvn -pl :longo-app-server -DskipTests compile exec:java \
  -Dexec.mainClass=io.github.ohyusu.longo.appserver.protocol.AppProtocolSchema \
  -Dexec.args="$PWD"
```

契约测试逐字节比较生成结果，阻止 Java、Schema 与 TypeScript 漂移。JSON Schema 主要用于 client request
shape 和 code generation；Runtime record constructor 与 strict codec 承担资源预算和语义校验边界。

### 9.1 自动化验证范围

协议验证覆盖严格 JSON 编解码、opaque identity、超限帧后的重新同步、生成物逐字节一致、
请求与响应关联、事件顺序、final digest、取消、审批和关闭。慢读、停止读取、输出失败与
terminal replay 场景检查有界队列及物理写出顺序；Session 与 Product read model 测试检查
查询不会提前打开 Provider 或创建任务。

Java 与 TypeScript 的跨进程测试使用真实 App Server 入口，验证初始化、任务执行、
Unicode 最终输出和关闭。Terminal 测试进一步覆盖输入、steering/follow-up、Session 选择、
精确分叉与恢复、交付证据、diff 分页和 artifact 浏览。相关测试分别维护在
`product/longo-app-server/src/test`、`product/clients/typescript/test` 和
`product/clients/terminal/test`。

打包测试应从已经组装的候选启动 Product Host，核对 bundled Runtime/JRE、实际入口、
Provider history、权限授予与撤销、跨进程 Session、恢复边界及凭据处理。
loopback Provider fixture 用于证明协议与工具闭环；在线 Provider、平台兼容性、签名、
公证与长时间运行稳定性各有独立的验收范围。

## 10. 发布与兼容性资格

当前 wire protocol 为 `2`，初始化必须精确匹配版本。修改协议时，应同时更新 Java wire
records、Schema、TypeScript 生成物和 golden corpus，并检查独立客户端的拒绝与兼容行为。
版本化 identity、摘要、持久化格式和审批绑定不能因展示名称变化而重新解释。

每次候选验收应记录精确源码版本、候选产物摘要、工具链版本、执行命令及结果。至少核对：

1. Java 与客户端的协议测试、生成物漂移检查及真实跨进程往返；
2. 背压、断连、重连、取消、审批、终态输出和未知结果的失败边界；
3. 从实际候选包启动的用户路径，包括无外部 Java/Node/Bun 的打包运行时；
4. 目标平台的安装、启动、退出、输入法与终端兼容性，以及适用的签名和公证；
5. 资源稳定性、协议兼容策略及独立安全复核的实际完成范围。

未执行或尚未闭合的检查应明确列为未验证。历史测试数量和旧运行记录不作为当前候选的
验收结论；协议模块的发布范围仍以本文件的产品边界及发布白名单为准。

### 恢复初始化与终端游标查询

首次 `initialize` 返回 Java 冻结的 `retainedRunIds`。客户端先等待原 `initialized`，再按这些身份
读取稳定 `runtime/snapshot`，最后接续高于各自水位的实时事件。

同一存活 Host 的新 Renderer 即使没有本地初始化缓存，也可使用空参数的 `runtime/attach`。
Host 只返回首次冻结的 `InitializeResult`；原 `initialized` 必须已写入协议 sink 并完成 flush，
原初始化发起的保留 Run 恢复循环也必须完成，才允许发布 attach 成功响应。这里的写出是 Host
协议输出边界，不代表浏览器已经收到网络帧。等待采用私有派生 stage，不阻塞请求调用线程，
关闭一条接入观察也不取消原初始化或原 Host 恢复工作。

接入客户端校验原协议版本与协商能力后，以当前 `runtime/list` 和各 Run 的 `runtime/snapshot`
重建成员身份；首次协商结果中的旧 `retainedRunIds` 不代替当前清单。初始化和同 epoch 重新接入
期间的实时事件只能有界暂存，不能自行授予 Run 成员身份。`runtime/list` 包含当前仍保留投影的
RUNNING 与 TERMINAL Run；终态按进程保留策略回收。

第一方 SDK 的 `initializeOrAttach()` 先尝试只读接入。只有精确的
`-32001 / protocol.not-initialized` 才允许一次首次初始化；如果此前已被旧控制器提交的初始化
抢先完成，而这次初始化明确返回 `-32002 / protocol.invalid-state`，客户端最多再尝试一次
只读接入。三次请求使用不同 RPC 身份，所有关闭边界继续拒绝状态晋升；网络故障、方法不支持、
版本或能力不兼容不会触发无限重试或重新协商。原 `initialize()` 和显式缓存恢复 API 仍保留，
第一方 Web 启动以 Host 的只读接入结果为准。

新终端从位置 0 开始消费输出。`terminal/open` 返回的 `nextCursor` 只覆盖本次交付的字符和显式
标记为 `truncated` 的前缀。即使子进程已写出提示符，只要打开响应没有交付字符也没有截断，
首次 `terminal/read` 仍从 0 读取。`terminal.outputCursor` 表示子进程输出的当前末尾。

`read_` 前缀只能用于 `terminal/read`，表达可重复查询的有界输出游标，不表达变更受理。
它不进入 Java 的产品请求身份账本；相同查询再次发送可以读取更新的输出。
其他产品请求仍由同一 Java `RequestLedger` 保留身份，响应字节回收后也不得重新执行；
达到进程身份预算时拒绝新身份，不销毁 Host，也不忘记已有身份。

WebSocket 只负责有界收发、排序和游标重放，不另设累计请求身份账本，也不因累计观察数量
重建 App Server。外层 `clientFrameId` 必须等于内层 JSON-RPC `id`；在途同 id 异体请求
由 Java dispatcher 拒绝。Session 写请求由原始 `commandKey` 或 delivery `operationId`
维持业务幂等，RPC id 不替代这些身份；其原有工作和控制容量仍然有效。
同 epoch 游标恢复继续使用已初始化的 Java authority；正常退出或真正协议故障均为该 Host
终态，重连不能在同一 epoch 下创建替代 authority。

WebSocket 用 JSON 字符串封装内层 JSONL 时，外层上限按 `2 × maxFrameBytes + 4096`
推导，以覆盖引号和反斜杠的再次编码。传输在发送任何字节前明确拒绝的本地请求只结清
该请求，不关闭已经建立的连接；可能已经发送的传输故障仍按原有故障路径处理。
