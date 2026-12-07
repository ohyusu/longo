# Execution reliability and recovery contract

English | [简体中文](EXECUTION_RELIABILITY.zh.md)

`longo-code` manages command execution, workspace snapshots, patch recovery and artifact evidence. See [Code contract (Chinese)](CODE_AGENT.zh.md) for public tools and write prerequisites.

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

`KNOWN_FAILURE` means only a provably undispatched operation, or a definite failure after dispatch with process tree, output and workspace all settled. If any post-dispatch proof is missing, return `UNKNOWN / STOP`, not ordinary failure, success or retry hint.

## 2. Command settlement

Each command has one internal lifecycle:

```text
CREATED → PREPARING → DISPATCHING → DISPATCHED → CAPTURING
        → PROCESS_EXITED → TREE_SETTLED → WORKSPACE_CAPTURED → SETTLED

pre-dispatch: FAILED_BEFORE_DISPATCH
post-dispatch: UNKNOWN_AFTER_DISPATCH
```

Settlement records three orthogonal dispatch/process/workspace states, complete stage history, observed child count, root exit, observed-tree settlement, workspace before/after digest, reason and backend cleanup result for the exact occurrence. `observedTreeSettled` states only that all currently captured ProcessHandles exited. `cleanupProven` also requires verified backend cleanup for the occurrence. Host runner uses `ProcessBuilder + ProcessHandle descendants` for best-effort cleanup. JDK descendant snapshots and PID reuse have races, and there is no current Unix process-group ownership, so the capability remains false rather than treating a destroy invocation as guaranteed cleanup. WORKSPACE completion covers only root exit, output capture, currently observable process tree and bounded workspace snapshot. When those facts are complete, publish root-scoped `SUCCEEDED` or `KNOWN_FAILURE`, but evidence remains `backendCleanupVerified=false / cleanupProven=false`; it does not establish closed-world effect containment. Timeout, cancel, interrupt, capture failure, observed live descendant or any other post-dispatch evidence gap remains UNKNOWN.

Hosts needing closed command-world containment must choose a mechanism that proves container occurrence cleanup. The current public path is a digest-pinned OCI command boundary with proven connection, binding and forced deletion. Host is suitable only for trusted, explicitly approved WORKSPACE interaction. Its success facts cannot be promoted to OS sandbox or complete effect containment.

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

Code maintains neither product collaboration profile nor static capability booleans:

- `readOnly()` is the sole workspace-authority truth.
- Default Host runner provides temporary HOME, minimal env and workspace/journal/settlement control, but occurrence explicitly reports `HOST_PROCESS / UNCONFINED`.
- `CodeWorkspace.Builder.isolateCommandsInContainer(...)` selects a closed Code-private OCI command runner. Only actually dispatched occurrences and their settlement enter final `execution.commandOccurrences`.

### 5.1 Digest-pinned OCI command boundary

OCI isolates only model-requested `run_command`. Provider calls, Runtime, file tools and evidence verification stay in the host process.

Fixed policy:

- Runtime must be an absolute `docker`/`podman` executable outside workspace and all writable mounts. At initialization bind client binary SHA-256; command occurrence digest includes policy version, client digest, image digest, platform and resource limits.
- At initialization discover connection once using standard host configuration. All subsequent run/rm explicitly pin Docker unix endpoint, or Podman unix endpoint / loopback Podman Machine SSH endpoint and absolute identity. Ambient context/host/SSH environment does not participate in workload control; remote TCP/SSH fails closed.
- Before capturing formal baseline, execute a random bidirectional sentinel using the same connection/image/workspace mount. Container must read host nonce and its output must be exactly visible on host as a regular file. Split daemon/world, one-way visibility or truncated output rejects workspace creation. Sentinel is always cleaned up.
- Image must be lowercase `name@sha256:<64 hex>`; platform explicitly `linux/<arch>`. Use `--pull=never` every time; image acquisition is a separate trusted host step.
- Each command creates a uniquely named container with fixed `--network=none --read-only --cap-drop=ALL --security-opt=no-new-privileges --init`, running as workspace directory Unix uid:gid. CPU, memory and PID come from the same bounded `OciResourceLimits`, defaults `4`, `12g`, `1024`; explicit configuration still obeys type bounds.
- Only workspace, task-private HOME and task-private TMP are writable bind mounts. Workspace root `.git` or in-workspace worktree gitdir/commondir is overlaid with readonly nested mount; external Git metadata pointer fails closed. Env file and `--cidfile` stay in owner-private host control directory that is never mounted. Creation must obtain a valid 64-digit container ID within 10 seconds; timeout, invalid ID or interruption becomes `DISPATCH_OUTCOME_UNKNOWN`.
- OCI workload inherits only `LANG/LC_ALL` from host. Provider key, token, arbitrary caller allowlist and host `PATH/JAVA_HOME/HOME` never cross boundary; container HOME/TMP/XDG point to task-private mounts.
- Do not substitute `--rm` for termination proof. Normal completion, timeout, cancel and interrupt all run `runtime rm --force <unique-name>`. Wrapped Process reports terminated only when control command exits 0 and client process has exited. Removal failure remains unsettled and Command Tool returns UNKNOWN, not ordinary failure.

Docker documentation states `--cidfile` writes container ID on creation and `--pull=never` disallows implicit pull. See [docker container run](https://docs.docker.com/reference/cli/docker/container/run/) for `--read-only`/resource/capability/init flags. `docker rm --force` sends SIGKILL to the main process before removing the container; see [docker container rm](https://docs.docker.com/reference/cli/docker/container/rm/). Equivalent Podman contracts: [podman-run](https://docs.podman.io/en/latest/markdown/podman-run.1.html) and [podman-rm](https://docs.podman.io/en/latest/markdown/podman-rm.1.html).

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

- Host runner is not a sandbox; network and filesystem outside workspace remain determined by host permissions.
- `ProcessHandle.descendants()` is a racy snapshot; double-forked/detached and unobserved processes may escape.
- POSIX process group reclaims only members still in that group. Children may create a new session/group, so it can improve local cleanup but cannot alone set `backendCleanupVerified` true.
- Journal has JVM/process-crash evidence, not a global transaction guarantee for disk controllers, power loss and directory-entry persistence.
- Source-tree digest is bounded, nonatomic scan. Beyond 20,000 files / 256 MiB reject command before dispatch; concurrent host modification still requires OS/worktree isolation.
- Artifact retention defaults to seven days and 16 MiB per stream; expiry/limit is an explicit fact, not pretended completeness.
- OCI flag and cleanup control-plane fixtures do not replace actual platform conformance. Docker, native Linux rootless/rootful, cgroup/SELinux, remote context, broad image provenance and residual container cleanup after Host crash must be verified separately for actual supported scope.

Recovery must verify original occurrence, outcome, permission and actual resource boundary. See [HarnessBench (Chinese)](HARNESSBENCH.zh.md) for real-task evaluation.
