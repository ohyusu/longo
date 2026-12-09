# Execution reliability and recovery contract

English | [简体中文](EXECUTION_RELIABILITY.zh.md)

`longo-code` manages command execution, workspace snapshots, patch recovery and artifact evidence. See [Code contract](CODE_AGENT.md) for public tools and write prerequisites.

## 1. Goals and factual chain

One Coding Tool invocation records the following facts in order.

```text
Tool Invocation
  → Runtime admission / exact policy
  → effect preparation
  → dispatch fact
  → process / filesystem settlement
  → bounded evidence
  → restart recovery or explicit UNKNOWN
```

`KNOWN_FAILURE` means only a provably undispatched operation, or a definite failure after dispatch with the observed process tree, output and bounded workspace capture all settled. It does not establish that unobserved descendants have exited. If any post-dispatch proof is missing, return `UNKNOWN / STOP`, not ordinary failure, success or retry hint.

## 2. Command settlement

Each command has one internal lifecycle:

```text
CREATED → PREPARING → DISPATCHING → DISPATCHED → CAPTURING
        → PROCESS_EXITED → TREE_SETTLED → WORKSPACE_CAPTURED → SETTLED

pre-dispatch: FAILED_BEFORE_DISPATCH
post-dispatch: UNKNOWN_AFTER_DISPATCH
```

The settlement record tracks dispatch, process exit and workspace capture separately. It includes the stage history, observed descendants, exit information, before/after workspace digests, reason and backend cleanup result for that command. `observedTreeSettled` means that every observed `ProcessHandle` has exited. `cleanupProven` additionally requires verified cleanup by the execution backend.

The host runner uses `ProcessBuilder` and `ProcessHandle.descendants()` for best-effort cleanup. Descendant snapshots and PID reuse can race with cleanup, and this runner does not own a Unix process group. The local OS sandbox confines descendants but cannot provide a restart-readable cleanup receipt. Both report `backendCleanupVerified=false / cleanupProven=false`. A command can return `SUCCEEDED` or `KNOWN_FAILURE` when root exit, output, the observed process tree and the bounded workspace snapshot are complete. This result does not prove that every descendant has exited. A timeout, cancellation, interruption, capture failure, live observed descendant or other missing post-dispatch evidence leaves the result UNKNOWN.

Use a digest-pinned OCI container when recovery must establish that the original execution domain has been removed. The runtime verifies the engine connection, workspace binding and container deletion. The unconfined host backend is suitable only for trusted commands; the local sandbox restricts commands but does not support durable cleanup. See [Product Host](PRODUCT_HOST.md) for permission-policy selection.

## 3. Artifact boundary

Current `ArtifactStore` is a public interface owned by Code. Ref, Range, Metadata, Provenance, Writer and File implementation also belong to the Code aggregate, not public Runtime API. Ref binds kind, retained size, SHA-256 and creation time. Model command results see only `artifact://<128-bit opaque id>`, retained size, SHA-256 and capture/truncation facts; host paths remain inside the store.

Write first enters an owner-only partial file. Force data and metadata separately before atomic rename. Reads require the caller-held Ref to match the sidecar exactly and check expiry, complete size and SHA-256 before every range read. Retain at most 16 MiB per stream. Model projection independently retains 64 KiB head and 64 KiB tail, without corrupting UTF-8 boundaries.

Schema v2 sidecar additionally binds producer, Run/Turn/ToolCall, operation id and source digest: for command output, operation is exact command digest and source is predispatch workspace digest; for patch backup, operation is journal id and source is backed-up file's old hash. Artifacts remain attributable independently of command evidence without duplicating a Run/Event model. Reader accepts only schema v2 with provenance; schema v1, unknown version or missing provenance rejects, without inventing historical attribution.

Lifecycle retains only original `createdAt + expiresAt`, not parallel `ACTIVE/EXPIRED` state that ages with the clock. Expiry immediately rejects reads. On Store reopen, scan only valid internal sidecars, delete matching data before metadata and actually reclaim storage. Do not guess or delete unknown-version or corrupt sidecars; leave them for host diagnosis.

## 4. Patch journal and recovery

An ordinary filesystem is not a cross-file transaction. Implementation claims only this provable protocol:

1. Complete parse/path/hash/stage.
2. Original content enters `PATCH_BACKUP` artifact.
3. Durable journal records old/new hash, permissions, staging path and commit prefix.
4. Record commit point immediately after each same-directory move.
5. Mark complete after verifying all new hashes; on failure roll back only the prefix still matching new hashes.

Restart recovery never replays patch. `all new` is completed; `all old` is rolled back. Only strict old/new mixture recovers in reverse order from validated backup. Any third state, missing/expired backup, unprovable permission, corrupt journal, parent-path symlink or recovery race yields `UNKNOWN`. UNKNOWN journal remains visible after any number of reopens; later patch/command in the same process also rescans and fails closed.

## 5. Workspace authority and occurrence evidence

`CodeWorkspace` controls file and command permissions. Product collaboration modes and approval policies remain in the host. Custom hosts check both through `CodeProductHost.requireRunPolicy(approvalPolicy, collaborationMode)` before task state is prepared. Before reserving new task state, the built-in local Product Host checks the configured OCI executable and host filesystem. When OCI is absent, runs in `DEFAULT` collaboration mode with `REQUEST_APPROVAL` or `AUTO_REVIEW` check the local sandbox launcher. Under every approval policy, `PLAN` rejects model-requested writes through the Product tool policy and capabilities, disables command dispatch, and requires no local command launcher. It retains the internal delivery-recovery authority needed to continue completed tasks without discarding their original evidence. The host rejects an unavailable mechanism before starting the new task. Opening the runner still rechecks the launcher and validates the actual execution environment; this early check does not launch a process, establish container readiness or prove cleanup. An already committed input is resolved against its original receipt rather than admitted again.

- `readOnly()` rejects writes and commands before execution. `CodeWorkspace.Builder.disableCommands()` disables command dispatch independently of the file-write policy. The first-party Plan host also denies write and command capabilities.
- Without an explicit isolation option, `CodeWorkspace` uses the host runner. It provides temporary HOME, a limited environment and workspace tracking, but reports `HOST_PROCESS / UNCONFINED`.
- `CodeWorkspace.Builder.isolateCommandsLocally()` selects Seatbelt on macOS or bubblewrap on Linux. Writes are confined to the workspace and private execution directories, network access is denied, and repository control metadata is protected. An unavailable or rejected sandbox does not run the requested program with full access. The sandbox reports `LOCAL_OS_SANDBOX / SAME_HOST_OS_ENFORCED`; this describes the selected mechanism, not proof of cleanup.
- `CodeWorkspace.Builder.isolateCommandsInContainer(...)` selects the OCI runner. Only actually dispatched commands and their settlement enter `execution.commandOccurrences`.

### 5.1 Digest-pinned OCI command boundary

OCI isolates only model-requested `run_command`. Provider calls, Runtime, file tools and evidence verification stay in the host process.

Fixed policy:

- Runtime must be an absolute `docker`/`podman` executable outside workspace and all writable mounts. At initialization bind client binary SHA-256; command occurrence digest includes policy version, client digest, image digest, platform and resource limits.
- At initialization discover connection once using standard host configuration. All subsequent create, start and cleanup operations explicitly pin Docker unix endpoint, or Podman unix endpoint / loopback Podman Machine SSH endpoint and absolute identity. Ambient context/host/SSH environment does not participate in workload control; remote TCP/SSH fails closed.
- Before capturing formal baseline, execute a random bidirectional sentinel using the same connection/image/workspace mount. Container must read host nonce and its output must be exactly visible on host as a regular file. Split daemon/world, one-way visibility or truncated output rejects workspace creation. Sentinel is always cleaned up.
- Image must be lowercase `name@sha256:<64 hex>`; platform explicitly `linux/<arch>`. Use `--pull=never` every time; image acquisition is a separate trusted host step.
- Each command creates a uniquely named container with fixed `--network=none --read-only --cap-drop=ALL --security-opt=no-new-privileges --init`, running as workspace directory Unix uid:gid. CPU, memory and PID come from the same bounded `OciResourceLimits`, defaults `4`, `12g`, `1024`; explicit configuration still obeys type bounds.
- Only workspace, task-private HOME and task-private TMP are writable bind mounts. Workspace root `.git` or in-workspace worktree gitdir/commondir is overlaid with readonly nested mount; external Git metadata pointer fails closed. Env file and `--cidfile` stay in owner-private host control directory that is never mounted. Creation must obtain a valid 64-character hexadecimal container ID within 10 seconds and persist it before sending start. Timeout, invalid ID or interruption becomes `DISPATCH_OUTCOME_UNKNOWN`. An absent container name cannot prove that a lost create request will not arrive later.
- OCI workload inherits only `LANG/LC_ALL` from host. Provider key, token, arbitrary caller allowlist and host `PATH/JAVA_HOME/HOME` never cross boundary; container HOME/TMP/XDG point to task-private mounts.
- OCI policy `oci-command-v5` retains the original execution-domain record in the private control directory. If start may have been requested, cleanup requires an engine exit receipt (`kill --signal=KILL` followed by successful `wait` returning a numeric exit status). Record the emptied domain before non-force `rm <container-id>`; then require a successful, nontruncated, empty `ps --all --no-trunc --filter=id=<container-id> --format={{.ID}}` observation. Neither an absent name after uncertain creation nor a successful force removal proves workload exit. Delayed start racing with removal requires a fresh exit receipt. Cleanup failure leaves the workspace occupied and the command outcome UNKNOWN.

The [OCI command runner](../../product/longo-code/src/main/java/io/github/ohyusu/longo/code/execution/OciContainerCommandRunner.java) implements this explicit create/start/exit/remove sequence. The product command runner never uses force removal as an exit receipt: an unavailable OCI runtime can leave workload processes unverified even when storage was deleted. The isolated benchmark evaluator has a separate, narrower cleanup contract.

Control-plane tests cover fixed argv, no host control-directory mounts, no Provider credential forwarding, pinned connection, remote connection rejection, bidirectional binding, readonly Git metadata overlay, cid handshake, UNKNOWN, unsettled cleanup failure, and occurrence/digest binding. These are reproducible synthetic fixtures. Actual OCI qualification separately records candidate, engine, platform, image, task, credential isolation, cleanup and independent verifier. One environment/task does not establish Docker, native Linux rootless/rootful, cgroup, SELinux, leftover cleanup after Host crash or malicious repository escape coverage, much less cross-platform unattended sandbox guarantees.

Workspace evidence consists of Git facts, observed/changed hashes, bounded source-tree digest, command settlement, patch recovery and verification relation. Only successful argv commands identified as Maven/Gradle/Javac/`git diff --check` under the project type frozen at workspace opening verify the tree at settlement. Ordinary exit-zero or shell commands do not establish verification relation; any subsequent source change moves it from CURRENT to STALE.

## 6. Fault injection matrix

| Window | Expected decision |
|---|---|
| missing executable / cwd / execute permission | KNOWN_FAILURE, not dispatched |
| stdout/stderr reader, artifact write, workspace capture | UNKNOWN_AFTER_DISPATCH |
| timeout / cancel / thread interrupt | terminate observed tree, UNKNOWN_AFTER_DISPATCH evidence; cancel still ends invocation with Runtime cancellation |
| parent exit, child still alive | UNKNOWN, even if best-effort kill subsequently exits |
| process crash after Nth patch move | completed, rolled back or UNKNOWN after reopen; never replay |
| patch journal write fails without workspace change | KNOWN_FAILURE; same-process reconcile as rolled back |
| external file modification after crash | UNKNOWN; do not overwrite external bytes |
| parent replaced by symlink after crash | JOURNAL_INVALID / UNKNOWN; do not recover across boundary |
| artifact missing/digest mismatch/expiry/out-of-range | fail closed; expired pair physically reclaimed on Store reopen |

## 7. Explicit residual risks

- The unconfined host runner inherits OS-level filesystem and network permissions. The local sandbox restricts writes and denies network access, but it is not a confidentiality boundary for every readable host file and cannot prove cleanup after a host crash.
- `ProcessHandle.descendants()` is a racy snapshot; double-forked/detached and unobserved processes may escape.
- POSIX process group reclaims only members still in that group. Children may create a new session/group, so it can improve local cleanup but cannot alone set `backendCleanupVerified` true.
- Journal has JVM/process-crash evidence, not a global transaction guarantee for disk controllers, power loss and directory-entry persistence.
- Source-tree digest is bounded, nonatomic scan. Beyond 20,000 files / 256 MiB reject command before dispatch; concurrent host modification still requires OS/worktree isolation.
- Artifact retention defaults to seven days and 16 MiB per stream; expiry/limit is an explicit fact, not pretended completeness.
- OCI flag and cleanup control-plane fixtures do not replace actual platform conformance. Docker, native Linux rootless/rootful, cgroup/SELinux, remote context, broad image provenance and residual container cleanup after Host crash must be verified separately for actual supported scope.

Recovery must verify original occurrence, outcome, permission and actual resource boundary. See [HarnessBench](HARNESSBENCH.md) for real-task evaluation.
