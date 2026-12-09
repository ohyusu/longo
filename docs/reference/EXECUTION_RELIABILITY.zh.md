# 执行可靠性与恢复契约

[English](EXECUTION_RELIABILITY.md) | 简体中文

`longo-code` 管理命令执行、工作区快照、补丁恢复与 artifact 证据。公开工具和写入前置条件见 [Code 契约](CODE_AGENT.zh.md)。

## 1. 目标与事实链

一次 Coding Tool 调用依次记录以下事实。

```text
Tool Invocation
  → Runtime admission / exact policy
  → effect preparation
  → dispatch fact
  → process / filesystem settlement
  → bounded evidence
  → restart recovery or explicit UNKNOWN
```

`KNOWN_FAILURE` 只表示可以证明没有派发，或派发后观察到的进程树、输出与有界工作区快照均已结算，从而确认失败；这不证明未被观察到的子进程已经退出。只要 dispatch 后任一证明缺失，就返回 `UNKNOWN / STOP`，而不是
普通 failure、success 或 retry hint。

## 2. Command settlement

单条命令有唯一内部生命周期：

```text
CREATED → PREPARING → DISPATCHING → DISPATCHED → CAPTURING
        → PROCESS_EXITED → TREE_SETTLED → WORKSPACE_CAPTURED → SETTLED

pre-dispatch: FAILED_BEFORE_DISPATCH
post-dispatch: UNKNOWN_AFTER_DISPATCH
```

结算记录分别跟踪命令派发、进程退出和工作区采集，包括各阶段记录、观察到的子进程、退出信息、执行前后的工作区摘要、原因以及本次命令的清理结果。`observedTreeSettled` 只表示观察到的所有 `ProcessHandle` 都已退出；`cleanupProven` 还要求执行后端确认清理完成。

宿主进程执行器使用 `ProcessBuilder` 和 `ProcessHandle.descendants()` 尽力清理进程。子进程快照和 PID 复用存在竞态，而且执行器没有独立的 Unix 进程组。本地操作系统沙箱能够限制子进程的权限，但不能提供重启后可核验的清理凭证。因此两者均报告 `backendCleanupVerified=false / cleanupProven=false`。主进程退出、输出捕获、可观察的进程树以及有界工作区快照均完整时，可以返回 `SUCCEEDED` 或 `KNOWN_FAILURE`，但这不能证明所有子进程都已退出。超时、取消、中断、采集失败、观察到仍在运行的子进程或其他派发后证据缺失，都使结果保持 UNKNOWN。

如果恢复流程需要确认原执行环境已经清理，使用固定镜像摘要的 OCI 容器。运行时检查引擎连接、工作区绑定和容器删除结果。不受隔离的宿主进程只适合受信任的命令；本地沙箱能限制权限，但不能提供持久化清理保证。权限策略如何选择执行方式见[产品宿主](PRODUCT_HOST.zh.md)。

## 3. Artifact boundary

当前 `ArtifactStore` 是 Code 模块持有的 public interface；Ref、Range、Metadata、Provenance、Writer 和
File implementation 也归属于该 Code 聚合，没有进入公共 Runtime API。Ref 绑定 kind、retained size、
SHA-256 和 creation time；模型的
command result 只见 `artifact://<128-bit opaque id>`、retained size、SHA-256 与 capture/truncation
facts，宿主路径只存在 store 内部。

写入先进入 owner-only partial，数据与 metadata 分别 force 后 atomic rename；读取要求调用方持有的
Ref 与 sidecar 完全一致，并在每次 range read 前校验 expiry、完整 size 和 SHA-256。单 stream
最多保留 16 MiB；模型投影独立保留 64 KiB head 和 64 KiB tail，UTF-8 边界不会产生伪损坏。

schema v2 sidecar 还绑定 producer、Run/Turn/ToolCall、operation id 与 source digest：command output 的
operation 是 exact command digest、source 是 dispatch 前 workspace digest；patch backup 的 operation
是 journal id、source 是被备份文件的 old hash。这样 artifact 独立离开 command evidence 后仍可归因，
又不复制一份 Run/Event 模型。当前读取器只接受 schema v2 且要求 provenance；schema v1、未知版本或
缺失 provenance 均拒绝读取，不补造历史归因。

生命周期只保留 `createdAt + expiresAt` 两个原始时间事实，不持久化会随时钟自然过时的
`ACTIVE/EXPIRED` 平行状态。到期后立即拒读；Store 重新打开时只扫描合法内部 sidecar，先删除对应 data、
再删除 metadata，实际回收存储。未知版本或损坏 sidecar 不猜测、不删除，留给宿主诊断。

## 4. Patch journal 与恢复

普通文件系统不是跨文件事务。实现只声明可证明的协议：

1. 全量 parse/path/hash/stage；
2. 原内容进入 `PATCH_BACKUP` artifact；
3. 持久 journal 记录 old/new hash、权限、staging path 与 commit prefix；
4. 每个同目录 move 后立即记录 commit point；
5. 验证全部 new hash 后标记完成；失败时仅回滚仍匹配 new hash 的前缀。

重启恢复不重放 patch。`all new` 裁决为 completed，`all old` 裁决为 rolled back，严格 old/new
混合才从已校验 backup 逆序恢复。任一第三状态、backup 缺失/过期、权限不能证明、journal 损坏、
父路径符号链接或恢复竞态都裁决为 `UNKNOWN`。UNKNOWN journal 在任意次数 reopen 后仍可见，且
同一进程后续 patch/command 也会重新扫描并 fail closed。

## 5. Workspace authority 与 occurrence evidence

`CodeWorkspace` 控制文件与命令权限。产品协作模式和审批策略由宿主负责。自定义宿主通过 `CodeProductHost.requireRunPolicy(approvalPolicy, collaborationMode)` 在准备任务状态前检查这两项策略。预留新任务状态前，内置 Local 产品宿主检查所配置的 OCI 运行器及宿主文件系统。未配置 OCI 时，`DEFAULT` 协作模式按审批策略检查所需的本地沙箱程序。`PLAN` 使用只读工作区，在派发前拒绝写入和命令，无需本地命令运行器。执行机制不可用就拒绝新任务。打开执行器时仍需再次检查运行器和实际执行环境；前置检查不启动进程、不证明容器就绪，也不证明已清理。已提交的同一输入按原始回执处理，不再次准入。

- `readOnly()` 在执行前拒绝写入和命令。
- 未指定隔离方式时，`CodeWorkspace` 使用宿主进程执行器。它提供临时 HOME、受限环境变量及工作区记录，但报告 `HOST_PROCESS / UNCONFINED`。
- `CodeWorkspace.Builder.isolateCommandsLocally()` 在 macOS 上选择 Seatbelt，在 Linux 上选择 bubblewrap。写入限于工作区及私有执行目录，禁止联网，并保护仓库控制元数据。沙箱不可用或系统拒绝应用隔离策略时，不会以完整权限执行原命令。`LOCAL_OS_SANDBOX / SAME_HOST_OS_ENFORCED` 表示所选执行机制，不代表已经确认清理完成。
- `CodeWorkspace.Builder.isolateCommandsInContainer(...)` 选择 OCI 执行器。只有实际派发的命令及其结算结果进入 `execution.commandOccurrences`。

### 5.1 Digest-pinned OCI command boundary

OCI 只隔离模型请求的 `run_command`。Provider 调用、Runtime、文件工具和证据校验留在宿主进程。

固定策略如下：

- runtime 必须是 workspace 与所有可写挂载之外的绝对 `docker`/`podman` executable；初始化时绑定
  client binary SHA-256，并把 policy version、client digest、image digest、platform 与资源上限写入
  command occurrence digest；
- 初始化只用宿主标准配置发现一次连接，之后所有创建、启动及清理操作都显式固定 Docker unix endpoint，或 Podman
  unix endpoint / loopback Podman Machine SSH endpoint 与绝对 identity；ambient context/host/SSH 环境不参与 workload control，远端 TCP/SSH fail closed；
- 正式捕获 baseline 前，用同一 connection/image/workspace mount 执行随机双向 sentinel；容器必须读到
  宿主 nonce，且其输出必须在宿主以普通文件精确可见。任何 split daemon/world、只单向可见或输出截断
  都拒绝创建 workspace；sentinel 总会清理；
- image 必须是 lowercase `name@sha256:<64 hex>`，platform 必须显式为 `linux/<arch>`；每次使用
  `--pull=never`，镜像获取属于单独的受信任宿主步骤；
- 每条命令创建唯一命名容器，固定 `--network=none --read-only --cap-drop=ALL --security-opt=no-new-privileges --init`，并以 workspace 目录的 Unix uid:gid 运行；CPU、memory、PID
  来自同一有界 `OciResourceLimits`，默认是 `4`、`12g`、`1024`，显式配置仍受该类型的范围约束；
- 仅 workspace、task-private HOME 与 task-private TMP 以可写 bind mount 进入容器；workspace 根 `.git`
  或 workspace 内 worktree gitdir/commondir 会以 readonly nested mount 覆盖，外部 Git metadata pointer
  fail closed；env file 与
  `--cidfile` 位于永不挂载的 owner-private host control directory。创建阶段必须在 10 秒内取得合法的 64 字符十六进制容器 ID，并在发出启动请求前持久化该 ID。超时、异常 ID 或中断均为 `DISPATCH_OUTCOME_UNKNOWN`；容器名称暂时不存在不能证明丢失响应的创建请求不会迟到。
- OCI workload 只从宿主继承 `LANG/LC_ALL`，Provider key、token、任意 caller 允许列表、宿主
  `PATH/JAVA_HOME/HOME` 均不跨边界；容器内 HOME/TMP/XDG 指向 task-private mount；
- OCI 策略 `oci-command-v5` 将原执行域记录保留在私有控制目录。若已可能发出启动请求，清理时必须取得引擎退出凭证（`kill --signal=KILL` 后成功执行 `wait` 并返回数字退出状态）。持久化执行域已清空的记录，再按原容器 ID 非强制执行 `rm`；随后要求 `ps --all --no-trunc --filter=id=<container-id> --format={{.ID}}` 成功返回未截断的空结果。创建不确定时名称不存在、强制删除成功，都不足以证明工作负载退出。若迟到启动与删除发生竞争，需重新取得退出凭证。清理无法确认时，工作区仍被占用，命令结果保持 UNKNOWN。

[OCI 命令执行器](../../product/longo-code/src/main/java/io/github/ohyusu/longo/code/execution/OciContainerCommandRunner.java) 实现上述创建、启动、退出及删除流程。产品命令执行器不使用强制删除作为退出凭证：OCI 运行时不可用时，即便存储已被删除，也可能无法确认工作负载已退出。独立评测器使用另一套范围更窄的清理契约。

控制面测试覆盖固定 argv、Host 控制目录不挂载、Provider 凭据不转发、连接固定、
远端连接拒绝、双向绑定、Git 元数据只读 overlay、cid handshake、UNKNOWN、
清理失败不结算以及 occurrence/digest 绑定。它们是可复现的 synthetic fixture。
实际 OCI 资格必须另外记录候选、引擎、平台、镜像、任务、凭据隔离、清理与独立 verifier。
单个环境或任务的结果不能外推到 Docker、native Linux rootless/rootful、cgroup、SELinux、
Host crash 残留回收或恶意仓库逃逸，更不能作为跨平台无人值守 sandbox 保证。

Workspace evidence 由 Git facts、observed/changed hashes、有界源码树 digest、command
settlement、patch recovery 和 verification relation 组成。只有基于 workspace 打开时冻结的项目类型、
被识别为 Maven/Gradle/Javac/`git diff --check` 的成功 argv 命令才验证它 settle 时的 tree；普通
exit-zero 或 shell 命令不建立验证关系，任何后续 source change 都把关系从 CURRENT 变为 STALE。

## 6. 故障注入矩阵

| 窗口 | 预期裁决 |
|---|---|
| missing executable / cwd / execute permission | KNOWN_FAILURE，未 dispatch |
| stdout/stderr reader、artifact write、workspace capture | UNKNOWN_AFTER_DISPATCH |
| timeout / cancel / thread interrupt | terminate observed tree，UNKNOWN_AFTER_DISPATCH evidence；cancel 仍以 Runtime cancellation 结束调用 |
| parent exit、child 仍存活 | UNKNOWN，即使 best-effort kill 后已退出 |
| patch 第 N 个 move 后进程 crash | reopen 后 completed、rolled back 或 UNKNOWN；从不重放 |
| patch journal 写失败且 workspace 未变 | KNOWN_FAILURE；同进程 reconcile 为 rolled back |
| crash 后文件被外部改写 | UNKNOWN；不覆盖外部 bytes |
| crash 后 parent 被换为 symlink | JOURNAL_INVALID / UNKNOWN；不跨 boundary 恢复 |
| artifact missing/digest mismatch/expiry/range 越界 | fail closed；expired pair 在 Store reopen 时物理回收 |

## 7. 明确保留的风险

- 不受隔离的宿主进程具有宿主的文件系统和网络权限。本地沙箱限制写入并禁止联网，但不能隔离所有可读的宿主文件，也不能证明宿主崩溃后的清理已经完成；
- `ProcessHandle.descendants()` 是竞态 snapshot，已 double-fork/脱离且未被观察的进程可能逃逸；
- POSIX 进程组只能回收仍留在该 group 的成员；子进程可新建 session/group，因此它可作为本地
  cleanup 改进，但不能单独把 `backendCleanupVerified` 置为 true；
- journal 对 JVM/process crash 有证据，不宣称磁盘控制器、断电和目录项持久化的全局事务；
- 源码树 digest 是有界、非原子扫描；超出 20,000 files / 256 MiB 时命令在 dispatch 前拒绝，
  并发宿主修改仍需 OS/worktree isolation；
- artifact 默认保留七天且每 stream 16 MiB；到期/超限是明确事实，不是假装完整。
- OCI flag 与清理语义的控制面夹具不替代真实平台 conformance；Docker、
  native Linux rootless/rootful、cgroup/SELinux、远端 context、广泛 image provenance 及 Host crash 后
  残留容器回收须按实际支持范围分别验证。

恢复操作必须核对原 occurrence、结果、权限和实际资源边界。真实任务的评测方法见 [HarnessBench](HARNESSBENCH.zh.md)。
