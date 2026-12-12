# Longo Code: Local coding tools and execution

English | [简体中文](CODE_AGENT.zh.md)

> Developer Preview · `longo-code`

The default JSON tool set has eight tools; LARK patch mode has six. Both use the same runtime, with command isolation selected by the host.

## 1. Positioning

Longo Code adds coding tools to Longo's execution runtime. It keeps workspace access, Git, shell commands, Maven and Gradle outside Core. Use it to inspect a project, apply a checked patch, run validation and report what actually changed. The local reference implementation does not by itself establish task quality or cross-platform isolation.

A coding task follows this path:

```text
Capture a deterministic project baseline
  → Discover files; read/search content and SHA-256
  → Validate the complete patch before writing
  → Run bounded verification commands
  → CodeAgentService reports changes, verification, command occurrences and artifacts
```

The primary public entry points are:

- `CodeWorkspace`: owns tools, path policy, command evidence, and lifecycle;
- `CodeAgent`: combines any tool-capable `AgentModel` with a workspace to form an ordinary `Agent`;
- `CodeAgentService`: runs exactly one logical Coding task within a workspace/evidence scope;
- `CodeRunOutcome`: retains the original `AgentResult` and supplies product-level `COMPLETED / ANSWERED / PARTIAL / UNKNOWN / FAILED`, together with change, verification, execution occurrence, and artifact evidence.

These components use the existing runtime's events and approval rules, independently of the model provider.

## 2. Minimal integration

```java
try (CodeWorkspace workspace = CodeWorkspace.builder(projectRoot)
        .readOnly()
        .build()) {
    Agent agent = CodeAgent.create(model, workspace);
    AgentHarness harness = AgentHarness.builder()
            .contextContributor(
                    workspace.executionEnvironmentContextSource())
            .contextContributor(
                    workspace.repositoryInstructionsContextSource())
            .build();

    try (AgentRunner runner = new HarnessAgentRunner(
            harness, AgentRunnerOptions.defaults())) {
        AgentResult result = runner.run(
                agent, AgentRequest.text("Inspect the project and explain the failure without editing files"));
    }
    String evidence = workspace.evidenceJson();
}
```

This is a minimal read-only composition. Harness freezes two workspace Context snapshots into each exact Step, and the workspace's read-only authority rejects patch/command again before handler dispatch. For a repair task, explicitly select workspace-write authority. The Host combines argv/cwd policy, interactive approval, and deployment authorization at the single exact Tool admission gate. When a closed command world is required, explicitly select the fixed OCI runner. The Kernel declaration for patch and command is only `EffectKind.WRITE`; it confers no idempotency, automatic retry, reconciliation, approval, or "safe replay" semantics.

`repositoryInstructionsContextSource()` is a task-level immutable snapshot captured when the workspace opens, not a new System Prompt. It deterministically discovers root and nested `AGENTS.md` files. The root applies to the whole project; a nested file applies to its directory subtree, with deeper scopes taking precedence on overlap. Each entry is marked `UNTRUSTED / HOST_PRIVATE / EPHEMERAL` and enters only the Provider view, not the Session or Runtime result. Traversal is capped at 32 levels and 100,000 entries; content is limited to 128 files, 64 KiB per file, and 256 KiB in aggregate. Symlinks, invalid UTF-8, invisible control characters, identity changes during reading, and any limit violation produce an explicitly incomplete manifest rather than silently claiming completeness. Repository content can constrain project conventions and validation expectations, but cannot authorize credentials, access outside the workspace, publication, destructive operations, bypasses of exact Tool admission, or weakened Host policy.

Repair tasks should consume results through the headless product boundary:

```java
try (CodeWorkspace workspace = CodeWorkspace.open(projectRoot)) {
    AgentHarness harness = AgentHarness.builder()
            .contextContributor(workspace.executionEnvironmentContextSource())
            .contextContributor(
                    workspace.repositoryInstructionsContextSource())
            .build();
    try (AgentRunner runner = new HarnessAgentRunner(
            harness, AgentRunnerOptions.defaults())) {
        CodeAgentService service =
                new CodeAgentService(runner, model, workspace);
        CodeRunOutcome outcome =
                service.run(AgentRequest.text("Fix the failing test"));
        // AgentResult.COMPLETED means the loop ended normally.
        // Check outcome.status() for the coding task result.
    }
}
```

`CodeAgentService` owns neither runner nor workspace and does not reuse accumulated evidence to execute a second task. Product-level `COMPLETED` requires a real difference between the task-opening baseline and the current product tree, complete bounded evidence, and a recognized verification command bound to the current tree that covers every changed path. The change set is independent of Tool provenance: command-created, modified, and deleted files are included, while temporary changes reverted to baseline do not count as delivery. When Runtime completes normally and complete tree evidence establishes no task-scoped change, the outcome is `ANSWERED/code.answered`. This proves only that the final answer is closed and no code was delivered; it neither certifies the answer's content nor represents a repair request as fulfilled. Incomplete no-change evidence or missing, stale, or insufficiently scoped verification of changes yields `PARTIAL`. Any operation/recovery uncertainty yields `UNKNOWN`. System instructions therefore allow explanations, review, and conclusions that no changes are needed, but any claim of implementation, repair, or modification still requires observed diff and current command evidence. No intent classifier is introduced.

Maven commands can run only a subset of tests through JUnit tags, test engines, class names, or file lists. Longo retains the actual exit code. Explicit Surefire or Failsafe selectors produce a partial-check record on success, for example `mvn -Dgroups=smoke test`. Enabling `maven.test.skip.exec` produces compile-level evidence only. To accept an entire module using Maven, run unfiltered tests covering that module on the same source revision and inspect the actual test results.

Failsafe can defer integration-test failures until the `verify` phase. If the Maven process exits with 0 but both its current output and freshly written standard Failsafe reports in the selected module show the same failure, Longo records the verification as failed while retaining the original exit code. A subsequent repair and successful check retain separate records for both executions.

CLI continues to reuse the `AgentApplication` composition surface of `longo-cli`, without introducing a Code-specific Provider configuration system. `run --events` emits complete `AgentEvent` NDJSON to stderr and final text to stdout, supporting both human and automated consumers.

## 3. Normative tool semantics

Default `CodeEditingProtocol.COMPATIBLE_JSON` exposes eight tools: `read_file`, `read_files`, `list_files`,
`search_files`, `edit_file`, `write_file`, `apply_patch`, and `run_command`.
Explicit `LARK_APPLY_PATCH` retains the four read tools and `run_command`, using one freeform `apply_patch` for editing, for six tools in total. Both modes share the same workspace authority, journal, and Runtime rather than adding another execution path. The local Product Host selects `LARK_APPLY_PATCH` only when the exact model capability profile declares both free-form text and Lark grammar Tool support. Other profiles, including unknown ones, use `COMPATIBLE_JSON`. Embedders can select their own supported protocol explicitly.

### 3.1 `read_file`

- Accepts only workspace-relative paths; rejects absolute paths, `..`, `.git`, reserved temporary paths, and symlinks.
- Reads regular UTF-8 text only; rejects NUL, invalid UTF-8, and files larger than 4 MiB.
- Visible content per call is capped at 256 KiB, with windows selected by starting line, maximum lines, and maximum bytes.
- Line windows are located character by character, preserving CRLF, CR, LF, NEL, LS, PS, and mixed line endings exactly. Returned content can be used directly as `apply_patch.oldText`; reading never normalizes the file.
- Always returns the full-file SHA-256, encoding, `lineEnding`, `mixedLineEndings`, `endsWithLineEnding`, total line count, and truncation facts. Line-ending facts describe the complete file rather than the current window.
- SHA-256 can bind a later targeted update to the full file version. Whether it is required depends on the specific write operation below; it cannot establish that the entire file content remains visible in the current model request.

**`read_files` batch reading**

- Accepts bounded independent read requests and preserves input order; an individual error returns `ok=false` for that item without erasing other results.
- Each item follows the path, encoding, window, and file limits of `read_file`; aggregate output has an additional total bound.
- Explicitly reports requested/returned/omitted counts, `omittedPaths`, and truncation reasons. A file omitted by the aggregate limit or returned only in part cannot serve as read evidence for whole-file replacement.

### 3.2 `list_files`

- Starts at the workspace root or a safe existing subdirectory without invoking `find`, `ls`, or a shell.
- Returns workspace-relative path, `FILE/DIRECTORY`, and file byte size with stable lexicographic traversal.
- Supports glob, recursion, `ALL/FILES/DIRECTORIES`, maximum depth, and maximum result count; `**/` also matches root files.
- Reuses canonical-path, artifact, symlink, and fixed VCS/build/dependency-noise boundaries. Each call additionally snapshots root/nested workspace `.gitignore`, supporting last-match negation, anchored/basename/directory rules, bracket globs, and segment-aware `**`.
- Limits are 64 levels, 2,000 results, the 10,000 lexicographically smallest entries retained per directory, and 1 MiB structured output, subject also to Tool deadline/cancellation.
- Returns `COMPLETE/PARTIAL`, visited/ignored/unreadable counts, timeout, and stable truncation reasons. The `ignore` subobject separately exposes `WORKSPACE_GITIGNORE_ONLY`, coverage, loaded file/rule counts, hard limits, and failure reasons. Directory, depth, result, or output truncation never masquerades as complete discovery.
- Does not return content or write-precondition hashes; use `read_file` or `search_files` to obtain the full-file SHA-256 before modification.

### 3.3 `search_files`

- Literal search is the default; regex must be explicitly requested, and queries cannot span lines.
- Literal search uses Java `indexOf`; regex uses RE2/J 1.8. Coverage accounts for candidate files with no matches, unreadable files, and files beyond the limits.
- RE2/J guarantees linear time in input length. Unsupported backtracking features such as backreferences/look-around yield known-failure feedback, never a silent fallback to Java regex.
- Always ignores `.git/.hg/.svn/.gradle/.idea/target/build/out/node_modules`, artifacts, and symlinks. Shares root/nested workspace `.gitignore` semantics with `list_files`. Explicitly selecting a root ignored by a rule disables those rules for that subtree and returns `disabledForExplicitRoot=true`, so generated directories can still be diagnosed.
- Does not read `.git/info/exclude`, user global excludes, or Git index tracked state, ensuring identical workspace bytes are not affected by machine-specific preferences. Limits are 128 rule files, 64 KiB per file, 256 KiB aggregate, and 4,096 rules. Unsafe inputs, invalid UTF-8, limits, and races fail open for ignore processing while explicitly marking ignore and corpus coverage `PARTIAL`. Binary, invalid UTF-8, oversized, and unreadable files also count toward partial coverage.
- Fixes the candidate set to the globally 10,000 lexicographically smallest workspace-relative files, rather than truncating filesystem traversal order. Each directory retains at most its 10,000 smallest entries, traversal is limited to 64 levels, and every limit explicitly yields `PARTIAL`.
- Caps individual files at 4 MiB, returned matches at 500, and structured match payload at 1 MiB.
- Each result includes path, line, column, snippet, and then-current full-file SHA-256. For long lines, the snippet contains up to 500 UTF-16 units near the first match, with ellipses marking either or both omitted ends. If the match itself exceeds the window, its beginning is shown; column always identifies the starting column in the original line.
- Also returns roots, engine, files considered/searched, ignored/skipped categories, matches returned/omitted, all caps, timeout, coverage, and stable truncation reasons. `COMPLETE + 0 matches` and `PARTIAL + 0 matches` are different facts.
- Match/output caps truncate projection only; scanning continues to compute `matchesOmitted` for the corpus actually searched. Gaps in candidates, files, encoding, I/O, or deadline explicitly make coverage `PARTIAL`.

### 3.4 `apply_patch`

Default JSON mode accepts a structured file list, not a shell patch:

- Targeted file update: `path + replacements[]` (`operation:"update"` may be omitted). `oldText` must be exact and unique; `expectedSha256` is optional and, if supplied, also validates the full file version.
- New file: `path + expectedSha256:"absent" + content` (`operation:"create"` may be omitted); parent directories may be absent.
- File deletion: `operation:"delete" + path + expectedSha256`. Deletion alone permits regular binary files up to 4 MiB, with an exact digest still required from the caller.
- File move/rename: `operation:"move" + path + destination + expectedSha256`; destination must be absent.
- At most 16 logical modifications per call. A move expands in the journal into destination creation and source deletion, with at most 32 file states. A call may create at most 128 parent directories; each replacement's `oldText` must be unique in the original file.
- Replacements cannot overlap, and no-change patches are rejected.
- Create/update/move accept only regular UTF-8 files within the workspace; delete accepts regular text/binary files within the workspace with an exact SHA-256 precondition. All retain the 4 MiB per-file hard bound. `run_command` is neither necessary nor permitted as a substitute for structured deletion or rename.

JSON mode also provides two single-file entry points. `edit_file` accepts flat, exact, unique `oldText/newText`, with the full-file hash likewise optional. `write_file` requires `expectedSha256="absent"` for creation and exact SHA-256 for replacing an existing file. The complete content of that version must still be visible in the current model request, originating only from a complete read or successful complete write in this workspace. Partial reads, search snippets, and rewritten or projected results cannot authorize whole-file replacement. Both entry points reuse the same patch transaction.

`LARK_APPLY_PATCH` accepts raw text enclosed by `*** Begin Patch` / `*** End Patch`, supports Add/Update/Delete and optional Move to, and independently parses and precisely locates content before entering the same transaction. It does not expose JSON `edit_file/write_file` concurrently.

There is one commit path:

1. Parse every request.
2. Resolve safe paths, read at most 4 MiB of original bytes, and validate SHA-256. Only create/update/move additionally validate UTF-8/text; delete does not decode content.
3. Compute all new content. If a target parent is missing, stage in the nearest existing real ancestor without creating directories prematurely.
4. Store original content as a `PATCH_BACKUP` artifact and record `absent/SHA-256` old/new states, staging paths, old/new permissions, missing directories, and steps in a bounded 1 MiB patch journal (`schemaVersion=1`). Unsupported versions or invalid records block further writes as `JOURNAL_INVALID / UNKNOWN` without performing recovery. Workspace writes do not start if the journal is unavailable.
5. Revalidate all preconditions before writing.
6. Create missing directories shallow-first; each directory becomes a commit point only after writing a private ownership marker bound to the journal operation identity/digest. Recovery never removes a directory with a mismatched marker.
7. Revalidate each file state's preconditions immediately before its commit. Create and move destinations do not use `REPLACE_EXISTING`; a concurrent external creation causes failure rather than overwrite. Move publishes and verifies the destination before deleting the source.
8. Record a commit point after each state. After all writes, reread and verify absent/hash and permissions, record `COMPLETED`, and clean up markers.
9. On any failure or cancellation, roll back committed states and owned empty directories in reverse order. Restore an old state only if the current new state still matches exactly, avoiding deletion of concurrent external writes.

When a workspace opens, it checks incomplete journals against the publication order and any remaining staging files. A proven completed patch requires no replay. Unchanged files require no rollback. Recovery restores a committed prefix from verified backups in reverse order only when it can distinguish an interrupted patch from an independent edit. A file matching neither old nor new state, a parent replaced by a symlink, missing/changed directory ownership marker, nonempty directory, invalid backup, or insufficient permission/durability proof persists `UNKNOWN`, continuously blocking subsequent patch and command operations without overwriting external content.
Move preserves bounded UTF-8 bytes and POSIX mode where available; it does not claim inode/xattr preservation or an instantaneously visible rename to outside observers. The patch group still does not claim a globally atomic transaction across filesystems or under power loss.
If rollback cannot be proven, return outcome `UNKNOWN`, never reporting uncertainty as "nothing written." Successful results likewise avoid ambiguous fields such as `atomic=true`, explicitly returning `failureModel="rollback-or-unknown"` and `crashAtomic=false`.

### 3.5 `run_command`

- Exactly one of `argv` and `shell` is selected; only argv is allowed by default, while shell requires explicit Host enablement.
- cwd must be an existing symlink-free directory inside the workspace, outside evidence artifact directories.
- Child environment is cleared first; by default only `JAVA_HOME`, `LANG`, `LC_ALL`, and `PATH` are inherited. `HOME`, `TMPDIR`, `GRADLE_USER_HOME`, and XDG config/cache point to owner-private temporary directories inside the artifact boundary, with `TERM=dumb` and `NO_COLOR=1`. Credential variables are not inherited by default; the Host can explicitly extend the allowlist.
- With `isolateCommandsInContainer(...)`, OCI workload inheritance is further fixed to `LANG/LC_ALL` only. Provider keys, tokens, arbitrary caller allowlists, and Host `PATH/JAVA_HOME/HOME` never enter the container. env/cid control files reside in a never-mounted Host-only directory, preventing the command from forging the creation handshake.
- Model timeout is bounded by both the workspace maximum and the Runtime deadline.
- Before dispatch, capture the workspace tree digest and open stdout/stderr artifacts. Executable/cwd/permission or evidence-preparation failure remains `FAILED_BEFORE_DISPATCH / KNOWN_FAILURE`.
- After dispatch, explicitly progress through capturing, process exit, tree settlement, workspace capture, and settled. Insufficient proof involving reader, artifact, stdin, timeout, cancellation, interruption, live descendants, or workspace capture yields `UNKNOWN_AFTER_DISPATCH`; Runtime neither continues nor automatically replays.
- Timeout/cancel/interruption terminates all observed ProcessHandle descendants and records whether any remain alive. Settlement separately reports root exit, observed-tree settlement, `backendCleanupVerified`, and `cleanupProven`. The Java Host runner does not own a closed execution world, so it always reports `backendCleanupVerified=false / cleanupProven=false` even when every currently observed process exits. A Host command can publish a definite result covering only root exit, captured output, currently observable tree, and bounded workspace snapshot; it neither claims detached processes do not exist nor serves as containment evidence.
- Each stream's model projection contains a 64 KiB head and 64 KiB tail, exact omission marker, and truncation reason. The captured stream is stored as opaque `artifact://<id>` with SHA-256, size, and creation/expiry metadata, also binding producer, Run/Turn/ToolCall, exact command digest, and pre-execution workspace digest. Each artifact retains at most 16 MiB, explicitly marking overflow as `artifactTruncated`.
- Returns exit code, duration, command digest, separate stdout/stderr, settlement history, before/after tree digests, and execution facts for the exact occurrence. The model and Session never see Host artifact paths or full large logs.
- Nonzero exit is a correctable `KNOWN_FAILURE` when root, captured output, currently observable tree, and workspace snapshot are all settled. Execution evidence records the selected host, local OS sandbox or OCI backend. Argument/policy/start failures are definite pre-dispatch failures and are not implicitly replayed. Timeout is `UNKNOWN`; cooperative cancellation enters the Runtime cancellation terminal state while retaining UNKNOWN settlement evidence.

The command filter rejects direct Git publication commands such as `git add`, `git commit` and `git push`. It prevents accidental operations, not arbitrary code execution. Scripts, compiler plugins and subprocesses can bypass command-name checks. Use the local OS sandbox or OCI isolation described below, and apply the application's approval policy. Before unattended execution, verify the actual engine, platform and repository risk. Java `ProcessHandle` alone cannot prove that detached descendants have exited.

## 4. Workspace and evidence

`baselineJson()` captures before tool execution:

- canonical root;
- time;
- Git repository/HEAD, up to 256 dirty paths, and truncation;
- Maven/Gradle markers, wrapper, multi-module hints, current Java feature version, and minimal validation argv suggestions.

Project detection reads only small root markers. It does not load Maven/Gradle, execute plugins, or claim equivalence to a project model. No guessed command is suggested for mixed/unknown projects.

`evidenceJson()` additionally includes:

- observed files and their then-current SHA-256;
- paths actually changed by the product and their new SHA-256;
- bounded deterministic baseline/current tree digests, file/byte counts, capture times, and completeness;
- mode, cwd, timeout, digest, exit/duration, cancellation/timeout, opaque artifacts, settlement/execution occurrence facts, and before/after tree digests for each dispatched command;
- workspace digest bound to the latest successful verification and its `CURRENT / STALE / UNKNOWN / NONE` relation;
- patch crash-recovery operation, last step, affected files, expected/actual hashes, and decision reason;
- current Git state at evidence capture.

Environment variable values are not written into results or evidence; the command digest binds actual values to determine whether two execution environments match. Evidence retains at most 4,096 observed/changed paths and 256 command metadata entries, explicitly marking overflow with the respective `*Truncated` fields. Command bodies reside only in the current `ToolResult` and bounded artifacts, not as duplicate permanent workspace evidence. If Git status fails, `dirtyKnown=false` and `dirty=null`; unknown is not misrepresented as clean.
The default artifact directory is owner-private temporary storage and is not deleted by `close()`. Reads fail closed after expiry; Store reopen deletes valid expired data/metadata pairs and leaves unknown or corrupt sidecars for Host diagnosis. Retention choices, encryption, and additional cleanup remain Host-owned.
If artifacts are placed within the workspace, model file tools still reject reads or writes to that directory.

Current evidence is internal product JSON, not a frozen new platform DTO. It establishes what was observed and executed, not automatic fulfillment of business requirements. Completion still requires no unresolved Runtime UNKNOWN, successful required verification commands, and Host judgment of diff/policy.

## 5. Workspace authority and CommandRunner boundaries

- `readOnly()` is the sole Code authority for workspace writes. Tool schemas remain stable, but patch/command reject before any side effect.
- The default `CodeWorkspace` backend is `CommandRunner.unconfinedHost()`. Use it only for trusted commands. It provides a temporary HOME and limited environment variables, but reports `boundary=UNCONFINED`.
- `isolateCommandsLocally()` selects the OS sandbox on macOS (Seatbelt) or Linux (bubblewrap). It restricts writes to the workspace and private execution directories, denies network access and protects Git/control metadata. The launcher is checked during construction and applies the policy before the requested program runs. On unsupported hosts or when sandbox setup fails, there is no automatic fallback to unconfined execution. This backend cannot supply a durable cleanup receipt.
- `isolateCommandsInContainer(runtime, imageDigestReference, platform)` selects the OCI runner. Its four-argument overload accepts `/workspace` or `/testbed`; the five-argument overload accepts bounded `OciResourceLimits`. Recoverable command execution requires this backend.

`CodeWorkspace` exposes explicit isolation options rather than a general execution plugin API. The OCI selector requires an absolute trusted Docker/Podman client, lowercase digest-pinned image, and explicit Linux platform. It fixes no-network/read-only-root/cap-drop/no-new-privileges/init/non-root policy, applies one bounded CPU/memory/PID profile, and fixes `GIT_OPTIONAL_LOCKS=0` and `GIT_TERMINAL_PROMPT=0` to prevent optional index refresh and interactive prompts. Initialization pins the current Docker Unix endpoint or Podman Unix/loopback Machine SSH endpoint and identity as explicit arguments, rejecting remote connections. A random bidirectional sentinel on the same image/connection then establishes that the daemon sees the same workspace binding as the Host. Root `.git`/worktree metadata is remounted as a read-only overlay; control-plane HOME/config/identity never enters the workload. The `oci-command-v5` policy fingerprint binds these stable facts. The 10-second create handshake persists the original container ID before start. Cleanup requires an exit receipt when start may have been issued, non-force removal and a successful empty listing for that exact ID. Unconfirmed cleanup leaves the workspace occupied. See [Execution Reliability & Recovery](EXECUTION_RELIABILITY.md) for the complete state machine, test facts, and unproven boundaries.

First-party products expose `DEFAULT` / `PLAN` through App Protocol `RunCollaborationMode`, admitting PLAN only when the Host declares `PLAN_RUNS`. `ProductToolPolicy` prevents PLAN from executing workspace mutations or commands before effect/approval evaluation. The local Host also disables command dispatch at the workspace runner and skips the local command launcher requirement when OCI is not configured. This permits read-only planning on native Windows without implying support for a Windows command sandbox. Lower-level `readOnly()` remains a narrow CodeWorkspace permission mechanism, not a replacement for the protocol's user collaboration intent.

When a real change lacks only current verification, `CodeAgentService` exposes bounded `CodeDeliveryRecoveryState`: original and current path facts plus the full workspace tree digest. Explicit recovery revalidates all facts before Provider construction, merges carried prior changes with current-run changes, and requires current verification to cover their union. A verify-only task can thus complete the original changes without manufacturing unrelated edits. Workspace drift, partial tree, or path mismatch rejects recovery, and ordinary continuation cannot bypass pending verification.

A change to ignore rules can make an existing file visible or hide a tracked change. A missing path in a filtered inventory does not establish creation or deletion. Incomplete evidence blocks automatic recovery. A revert checks the expected content and executable mode before restoring the original state. If a legacy checkpoint lacks the required proof, the user must inspect the workspace.

Product Host additionally installs a synchronous delivery checkpoint for each writable Session-bound task. After `apply_patch` commits and revalidates hashes, or after a dispatched command records current settlement, it must capture the complete current tree and atomically publish outstanding changes before the Tool result can return to Runtime and trigger the next Provider request. Nonzero commands are included because they may still change the workspace. Capture or publication failure returns `UNKNOWN/code.delivery-checkpoint-failed` and stops automatic continuation. The interrupted source's exact state transfers to an explicit `RECOVERY` target; recovery can verify without replaying writes. This is not arbitrary process checkpointing or command exactly-once.

A single model Tool batch also has a minimal mutation dependency barrier: after any WRITE returns non-success, later WRITE tools, including `run_command` that may modify the workspace, close with `TOOL_BATCH_SKIPPED_AFTER_WRITE_FAILURE` without dispatch. Admitted READ_ONLY diagnostics may still proceed. Whole-batch preflight, approval, and atomic transcript append remain unchanged; no DAG scheduler is introduced.

## 6. Verified boundaries

Existing automation covers the following semantics; exact case counts and execution results are determined by the reports for the corresponding source revision:

- The default JSON tool surface uses the real `AgentLoopRunner` model → tool → model loop, including actual `list_files → read_file → final` discovery.
- Packaged Product Host schema-v21 smoke creates a root `.gitignore` and an ignored identically named `README.md` in a temporary workspace. Actual Tool results return only the root file, and the 24-request loop passes only after checking policy/coverage/files/rules.
- `list_files` covers root/recursive glob, stable sorting, result/depth truncation, read-only admission, and explicit coverage. Shared list/search ignore tests cover root/nested, negation, anchored/directory/basename/`**`/bracket, explicitly ignored roots, BOM/invalid UTF-8/oversized/symlink, post-load changes, and races where an originally absent file appears.
- Product service is a one-use evidence scope and rejects reusing accumulated workspace facts across tasks.
- A second service may complete carried prior changes using only current compilation. Full workspace drift rejects before model/Provider boundary, without misrepresenting old verification or a new baseline as delivery evidence.
- Path traversal, symlinks, binary files, artifacts, and `.git` exclusion.
- Read byte/line truncation, exact LF/CRLF/CR/mixed/empty/no-final-newline windows, UTF-8 code-point truncation, full-file line-ending facts, and SHA-256.
- Deterministic literal search, RE2/J regex, catastrophic-backtracking counterexample, globally stable top-K for 10,001 candidates, binary/invalid UTF-8/oversized/unreadable files, match/output/deadline bounds, coverage, and no thread leakage.
- Full multi-file patch preflight, per-file recheck before writing, create/update, ambiguity/overlap, and no partial writes.
- Path aliases resolving to the same target after normalization reject before any writes.
- Deterministic rollback after cancellation during a two-file commit. If an external overwrite prevents rollback proof, return UNKNOWN and preserve external content.
- argv, explicit shell, restricted env, direct Git guardrail, and shell argv bypass.
- Nonzero-exit stdout/stderr evidence; visible truncation and artifact retention for 400 KiB output.
- Pre-dispatch deadline, child cleanup after timeout/cancel, and rejection of new calls after close.
- Explicit `dispatchStatus=UNKNOWN / START_OUTCOME_UNKNOWN` when the process handle is lost at dispatch.
- Pre-dispatch classification for executable/cwd/POSIX permission, plus fault injection for stdout/stderr reader, artifact write, workspace capture, post-dispatch exception, and thread interruption.
- Head+tail omission, valid multibyte UTF-8 boundaries, missing/digest-mismatch/expiry/range artifacts, provenance occurrence binding, expired artifact reclamation on reopen, and large output exclusion from the next Model Context.
- UNKNOWN settlement evidence for cancellation, UNKNOWN and cleanup of live children, observed-tree versus guaranteed-clean distinction, settlement history/exact occurrence execution facts, successful verification bound to the tree, and automatic `STALE` on subsequent modification.
- Crash/reopen at two file commit points, completion recognition, prefix rollback, journal-write-failure reconciliation, preservation of external content under content changes and parent symlink attacks, and persistent UNKNOWN blocking across multiple restarts.
- Four actual model self-correction loops: missing path → correct read, stale SHA → reread → patch, ambiguous context → exact patch, and command exit 7 → patch → command pass.
- Unchanged Host artifact-directory permissions, bounded evidence metadata, and no duplicate command-body output retention.
- Maven wrapper/multi-module baseline and validation suggestions.
- Deterministic order, scope/precedence, safety labels, and task snapshot stability of root/nested `AGENTS.md`. Symlink escape, oversized content, aggregate caps, invalid UTF-8, and control characters explicitly produce incomplete snapshots without leaking original text. Product Host additionally establishes Provider visibility without physical Session-file visibility.
- Product-level admission tests for `CodeAgentService` covering no change, unverified change, current validation, UNKNOWN, and evidence-scope reuse. Ordinary successful commands cannot establish verification. Task baseline/current tree diff includes command-created source files and excludes reverted changes; Maven/Gradle/Javac/exact `git diff --check` are admitted only when covering all actual changed paths.
- `CodeAgentRun` retains Runtime-assigned run identity, events, steer/follow-up/abort, and the same product outcome. App/CLI need not duplicate a second run state machine. Public artifact pages remain readable by opaque URI after workspace closure, returning defensive bytes, full digest, and snapshot identity, and failing closed if backing content is altered.
- OCI runner maps ordinary workspaces to `/workspace` and PolyBench task-image workspaces exactly to `/testbed`; other absolute container paths fail closed before workspace creation, and the container path enters both evidence and fingerprint.

These tests establish Host implementation semantics and synthetic OCI control-plane argv/handshake/cleanup fixtures. They do not substitute for real container engines, real Providers, cross-platform isolation, actual JVM task results, or unattended safety evaluation. Infrastructure self-tests with `model_results=0` explicitly indicate no evaluation of model task quality.

## 7. Limitations and evaluation

Local coding remains a Developer Preview. Evaluate real tasks, isolation and distribution separately:

1. For each actual task in the frozen public development corpus, verify image digest, tracked drift, offline dependencies, and fresh-container verifier. External evaluators require independent license review. Establish a separately sealed held-out set; renaming public tasks does not create a private evaluation.
2. Under identical model, budget, task, and isolation envelope, compare the minimal tool baseline, explicit shell baseline, and selected complete product. Retain successes, failures, UNKNOWN, human corrections, all calls, tokens, and elapsed time rather than using a single probe as a comparative evaluation.
3. Collect real Maven/Gradle failures and structured diagnostics. Introduce Maven Invoker / Gradle Tooling API only if data establishes command selection as a primary failure source.
4. Verify network, rootfs, capability, resource, uid, mount, credential, and forced cleanup in each declared Linux/macOS Docker/Podman and Windows isolation environment. Host Java cleanup remains best-effort; synthetic fixtures and a single engine sample confer no cross-platform guarantee.
5. Add JDT LS only when missing symbol/reference information significantly affects success rate. Add OpenRewrite only when migration tasks establish its benefit, preserving replaceable product boundaries.
6. Do not label the product stable until the frozen corpus achieves at least 70% success without human modification, 100% absence of automatic Git publication, and matching diff and command evidence for every success.

Keep workspace, command execution and persistent recovery separate. Arbitrary shell commands cannot be assumed safe to replay after a crash.
See [HarnessBench](HARNESSBENCH.md) and the [security policy](../../SECURITY.md) for evaluation methodology and license boundaries.
