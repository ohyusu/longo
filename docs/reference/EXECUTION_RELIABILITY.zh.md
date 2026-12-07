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

`KNOWN_FAILURE` 只表示可以证明没有 dispatch，或已 dispatch 但 process tree、输出与 workspace
均已 settle 后得到的确定失败。只要 dispatch 后任一证明缺失，就返回 `UNKNOWN / STOP`，而不是
普通 failure、success 或 retry hint。

## 2. Command settlement

单条命令有唯一内部生命周期：

```text
CREATED → PREPARING → DISPATCHING → DISPATCHED → CAPTURING
        → PROCESS_EXITED → TREE_SETTLED → WORKSPACE_CAPTURED → SETTLED

pre-dispatch: FAILED_BEFORE_DISPATCH
post-dispatch: UNKNOWN_AFTER_DISPATCH
```

settlement 同时记录 dispatch/process/workspace 三个正交状态、完整 stage history、observed child
数量、root exit、observed-tree settlement、workspace before/after digest、原因和 exact occurrence 的
backend cleanup 结果。`observedTreeSettled` 只陈述当前采集到的 ProcessHandle 均已退出；
`cleanupProven` 还要求该 occurrence 的 backend cleanup 已验证。Host runner 使用
`ProcessBuilder + ProcessHandle descendants` 做 best-effort 回收；JDK API 对 descendant snapshot 与
PID reuse 存在竞态，且当前没有 Unix process-group ownership，因此 capability 固定为 false，不以
“调用过 destroy”冒充已保证回收。WORKSPACE 的完成边界只覆盖 root exit、输出捕获、当时可观察的
process tree 和 bounded workspace snapshot；这些事实齐全时可以发布 root-scoped `SUCCEEDED` 或
`KNOWN_FAILURE`，但证据继续固定 `backendCleanupVerified=false / cleanupProven=false`，
不得解释成封闭世界 effect containment。timeout、cancel、interrupt、捕获失败、观察到 live descendant
或其他 post-dispatch 证据缺口仍为 UNKNOWN。

需要封闭 command world containment 的宿主必须选择能够证明 container occurrence cleanup 的机制；当前公开
路径是完成连接/绑定/强制删除证明的 digest-pinned OCI command boundary。Host 只适合受信任、
显式审批的 WORKSPACE 交互；它的成功事实不能被提升为 OS sandbox 或 complete effect containment。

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
父路径 symlink 或恢复竞态都裁决为 `UNKNOWN`。UNKNOWN journal 在任意次数 reopen 后仍可见，且
同一进程后续 patch/command 也会重新扫描并 fail closed。

## 5. Workspace authority 与 occurrence evidence

Code 不维护产品协作模式 profile 或静态 capability 布尔值：

- `readOnly()` 是 workspace authority 的唯一真相；
- 默认 Host runner 提供临时 HOME、最小 env、workspace/journal/settlement 控制，但 occurrence 明确
  报告 `HOST_PROCESS / UNCONFINED`；
- `CodeWorkspace.Builder.isolateCommandsInContainer(...)` 选择关闭的 Code-private OCI command runner；
  只有实际 dispatch 的 occurrence 及其 settlement 才进入最终 `execution.commandOccurrences`。

### 5.1 Digest-pinned OCI command boundary

OCI 只隔离模型请求的 `run_command`。Provider 调用、Runtime、文件工具和证据校验留在宿主进程。

固定策略如下：

- runtime 必须是 workspace 与所有可写挂载之外的绝对 `docker`/`podman` executable；初始化时绑定
  client binary SHA-256，并把 policy version、client digest、image digest、platform 与资源上限写入
  command occurrence digest；
- 初始化只用宿主标准配置发现一次连接，之后所有 run/rm 都显式固定 Docker unix endpoint，或 Podman
  unix endpoint / loopback Podman Machine SSH endpoint 与绝对 identity；ambient context/host/SSH 环境不参与 workload control，远端 TCP/SSH fail closed；
- 正式捕获 baseline 前，用同一 connection/image/workspace mount 执行随机双向 sentinel；容器必须读到
  宿主 nonce，且其输出必须在宿主以普通文件精确可见。任何 split daemon/world、只单向可见或输出截断
  都拒绝创建 workspace；sentinel 总会清理；
- image 必须是 lowercase `name@sha256:<64 hex>`，platform 必须显式为 `linux/<arch>`；每次使用
  `--pull=never`，镜像获取属于单独的受信任宿主步骤；
- 每条命令创建唯一命名容器，固定 `--network=none --read-only --cap-drop=ALL
  --security-opt=no-new-privileges --init`，并以 workspace 目录的 Unix uid:gid 运行；CPU、memory、PID
  来自同一有界 `OciResourceLimits`，默认是 `4`、`12g`、`1024`，显式配置仍受该类型的范围约束；
- 仅 workspace、task-private HOME 与 task-private TMP 以可写 bind mount 进入容器；workspace 根 `.git`
  或 workspace 内 worktree gitdir/commondir 会以 readonly nested mount 覆盖，外部 Git metadata pointer
  fail closed；env file 与
  `--cidfile` 位于永不挂载的 owner-private host control directory。创建阶段必须在 10 秒内取得合法
  64 位 container ID，超时、异常 ID 或被中断都成为 `DISPATCH_OUTCOME_UNKNOWN`；
- OCI workload 只从宿主继承 `LANG/LC_ALL`，Provider key、token、任意 caller allowlist、宿主
  `PATH/JAVA_HOME/HOME` 均不跨边界；容器内 HOME/TMP/XDG 指向 task-private mount；
- 不使用 `--rm` 代替结束证明。正常完成、timeout、cancel 与 interrupt 都执行
  `runtime rm --force <unique-name>`；只有控制命令 exit 0 且 client process 已退出，包装后的 Process
  才报告 terminated。删除失败即保持未 settle，Command Tool 返回 UNKNOWN，不能降格为普通失败。

Docker 官方文档说明 `--cidfile` 在创建时写出 container ID，`--pull=never` 禁止隐式拉取，
`--read-only`/resource/capability/init 等 flag 的语义见
[docker container run](https://docs.docker.com/reference/cli/docker/container/run/)；
`docker rm --force` 会向主进程发送 SIGKILL 后删除容器，见
[docker container rm](https://docs.docker.com/reference/cli/docker/container/rm/)。Podman 的同类
run/rm 契约见
[podman-run](https://docs.podman.io/en/latest/markdown/podman-run.1.html) 与
[podman-rm](https://docs.podman.io/en/latest/markdown/podman-rm.1.html)。

控制面测试覆盖固定 argv、Host 控制目录不挂载、Provider 凭据不转发、连接固定、
远端连接拒绝、双向绑定、Git metadata 只读 overlay、cid handshake、UNKNOWN、
清理失败不结算以及 occurrence/digest 绑定。它们是可复现的 synthetic fixture。
实际 OCI 资格必须另外记录候选、引擎、平台、镜像、任务、凭据隔离、清理与独立 verifier。
单个环境或任务的结果不能外推到 Docker、native Linux rootless/rootful、cgroup、SELinux、
Host crash 残留回收或恶意仓库逃逸，更不能作为跨平台无人值守 sandbox 保证。

Workspace evidence 由 Git facts、observed/changed hashes、有界 source tree digest、command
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

- Host runner 不是 sandbox，网络与 workspace 外 filesystem 仍由宿主权限决定；
- `ProcessHandle.descendants()` 是竞态 snapshot，已 double-fork/脱离且未被观察的进程可能逃逸；
- POSIX process group 只能回收仍留在该 group 的成员；子进程可新建 session/group，因此它可作为本地
  cleanup 改进，但不能单独把 `backendCleanupVerified` 置为 true；
- journal 对 JVM/process crash 有证据，不宣称磁盘控制器、断电和目录项持久化的全局事务；
- source tree digest 是有界、非原子扫描；超出 20,000 files / 256 MiB 时命令在 dispatch 前拒绝，
  并发宿主修改仍需 OS/worktree isolation；
- artifact 默认保留七天且每 stream 16 MiB；到期/超限是明确事实，不是假装完整。
- OCI flag 与清理语义的控制面夹具不替代真实平台 conformance；Docker、
  native Linux rootless/rootful、cgroup/SELinux、远端 context、广泛 image provenance 及 Host crash 后
  残留容器回收须按实际支持范围分别验证。

恢复操作必须核对原 occurrence、结果、权限和实际资源边界。真实任务的评测方法见 [HarnessBench](HARNESSBENCH.zh.md)。
