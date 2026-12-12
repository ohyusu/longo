# First-party Coding Product Host and Developer Distribution

English | [简体中文](PRODUCT_HOST.zh.md)

> This document describes the Developer Preview product host, configuration, and distribution boundaries. Model quality, real-platform operation, signing, and notarization must be verified separately for the actual candidate. Source configuration and test entry points do not constitute formal release qualification.

## 1. Product boundary

`longo-product-host` is the first-party `CodeProductHost` discovered by the App Server production entry point. It composes the existing Runtime, Coding workspace, Provider adapters, and App Protocol into one actual product path, without introducing Provider, terminal, or distribution logic into Core.

Interactive Terminal TUI currently consumes the original App run/session entry point. A product runtime with Session authority enabled directs users to `longo --web` before the TUI enters READY; Web / Desktop provides the product Session conversation interface.
The TUI capabilities described below apply only to the original App entry point and do not claim TUI support for the shared Session authority.

- Host publishes available Providers from installed first-party Provider factories. The current distribution build requires `deepseek`, `openai`, `openai-compatible`, and `zhipu`; Anthropic remains an optional ecosystem bridge pack outside this distribution manifest. Terminal and Host validate selections against the installation manifest supplied by a trusted launcher. User configuration cannot expand installed capabilities; each Provider retains its own identity and key namespace. Java Host receives credentials through the process environment only. Before starting Host, the self-contained terminal resolves selection from strict configuration and the operating-system credential store, injecting only the selected Provider's credentials into child-process memory. Headless/CI still uses explicit environment injection by an external secret manager.
- DeepSeek uses a first-party direct indexed-SSE adapter: the product directly owns JDK 17 `HttpClient`, a strict UTF-8/SSE reader, and a bounded parsing executor, without a general stream merger that loses extension fields. This adapter does not depend on the OpenAI SDK. DeepSeek defaults to `reasoning_effort=auto`; actual requests follow the published profile and adapter contract, and `max` requires explicit selection. Private `reasoning_content` from tool turns is separated from visible text, persisted atomically with ToolCall, and returned intact on the next request. Final-answer reasoning is discarded, never entering TUI, ordinary events, or diagnostics.
- The OpenAI pack directly maps the official Java SDK Responses API to `AgentModel`, preserving exact ToolCall IDs, stateless continuation of encrypted reasoning/response output items, structured output, response identity, and explicit usage. SDK transport retry is fixed at 0. Longo's Java Host still owns the Tool loop, failure truth, and Session. Anthropic integrates through the optional Spring bridge.
- Process startup fully validates environment, workspace, and OCI configuration but constructs the selected Provider only when each `run/start` opens a new task. Each task owns and closes its Runner, Workspace and Provider handle. The process has a 256-task lifetime limit.
- The Host allows up to three total attempts for selected known transient failures without a response identity, subject to the deadline. These include selected DeepSeek connection failures and HTTP 429 for DeepSeek, OpenAI and compatible endpoints. In single-dispatch accounting mode the accounting layer owns retries. Timeout and output-token limits remain bounded. Each call projects termination kind, stable error code, whether events have streamed, whether response identity was observed, and caller cancellation into live `provider/call`, Review, and recoverable Run evidence, without retaining Provider error bodies or response IDs or hiding retries based on diagnostic results.
- Before each Provider call the product detects consecutive known no-progress tool turns. Only identical tool name, canonical arguments, outcome, disposition, error code, and actual structured/text result accumulate. The third occurrence suggests changing strategy; the fifth requests stopping. Hints enter only the current model view, not Session. `UNKNOWN` does not participate.
- The DeepSeek product uses its 1M context and configured maximum output budget to mechanically project old ToolResult values without model calls. The latest two results, all `UNKNOWN` results, ToolCall, and private reasoning continuation remain complete. Older results are replaced by length, SHA-256, and Unicode-safe head/tail previews. Full original text remains in local Session; projection introduces no hidden tokens or costs.
- Each `run/start` captures a bounded deterministic repository `AGENTS.md` snapshot when opening the workspace. Root applies to the whole project, nested applies only to its subtree, and deeper scope takes precedence. Strict UTF-8, no-symlink, before/after file identity, 64 KiB per file, 256 KiB aggregate, and other gates apply before content enters the Provider view as `UNTRUSTED / EPHEMERAL` ContextSource, never upgraded to System instructions or written into Session. Any gap produces an explicitly incomplete manifest.
- Agent Skills reuse the standard `SKILL.md` parser/package digest in `longo-skills`, without a Product DSL. Java discovers metadata from project/user roots `.longo/skills` and `.agents/skills`, with project overriding same-name user skills. Browser can select only Java-issued identities. Explicit prompt selection applies only to the current USER prompt; models may progressively activate through read-only `load_skill`. Instruction bodies enter as untrusted Context, and `allowed-tools` never grants permissions. Supporting resources are read within bounds by package-relative path only after activation and full package-digest revalidation; scripts never execute automatically.
- Workspace must already exist and resolve to a real path.
- Composer `@file/@directory` search and file preview use the same Java read-only `WorkspaceReferenceService` from `longo-code`, sharing canonical paths, root/nested `.gitignore` snapshots, stable sorting, `COMPLETE/PARTIAL` coverage, and resource limits with model-facing discovery. Search identity is merely Java-derived path/kind binding, not an authorization token. Submission and preview recheck path, kind, symlink, size, and current digest. Preview accepts strict UTF-8 text only, rejects NUL/binary, returns byte/line windows, and rechecks file identity before and after reading. Browser does not read Host paths; Product browsing also generates no Agent Tool events or workspace evidence.
- Each terminal task uses a persistent Session by default. If ID is omitted the client generates a new one; an explicit ID restores from the same file log and continues appending. Java Host binds an owner-private Session package to canonical workspace (catalog format defined solely by `ProductSessionCatalogMetadata.FORMAT_VERSION`), providing bounded reverse-chronological project session summaries, atomic forks from the latest tip or explicit completed historical turn, independent parent-closed family reads, and privacy-safe display pages on fixed snapshots. Display pages include only USER and final ASSISTANT without ToolCall, explicitly excluding system/context/tool/private continuation and applying Unicode sanitization and UTF-8/page limits. `--continue`, startup `--resume`, and TUI `/resume` search selector consume this boundary. In READY state, `/new` selects a new safe ID and clears the disposable view without restarting Runtime, while `/fork` retains the verified view and selects a new branch with the exact inherited profile. After preferences change, explicitly use `/fork --current-model-profile` to copy the same committed tip while binding only the new package to Host's current profile. `/history` marks final assistant messages with `vN`; `/fork --at N` forks from that exact historical turn and can combine with the current-profile option. `/branches [query]` reads the current root family from independent `session/lineage`, always retaining the selected Session's complete ancestor path rather than fabricating a tree from the latest 100 summaries. Across profiles, private Tool continuation bound to the old provider/protocol/model remains byte-for-byte in Session but is replaced by explicit neutral continuation in the target Provider view. Tool calls/results remain unchanged, and old-model private reasoning is not sent to the new model. The file log stores session facts only and does not determine Coding task success.
- Sessions separately retain the creation and current model profiles, including Provider, model, reasoning effort, maximum output tokens, and output-budget mode. An ordinary run without a new profile continues using the current one. An empty session or one with a completed previous turn can explicitly select a new profile; Host first clears tool-call cache associated with the old model, then writes the current profile. Creation profile and fork origin remain intact. Recovery of an unfinished turn retains the original profile.
- Java `ProductModelCatalog` publishes selectable profiles based on installed Providers, available credentials, and model discovery results. Terminal lists are searchable by Provider, model, and mode. Built-in DeepSeek models are `deepseek-flash` and `deepseek-v4-pro`, with reasoning effort `auto/off/low/high/max`. Other models can come from configuration or discovery. Persisted default affects only the initially selected item, not catalog order. Desktop/Browser Composer may submit only Host-published profile IDs, never concatenate model or reasoning itself. An OpenAI-compatible endpoint uses only that endpoint's selected model and discovery snapshot; model identity alone does not prove reasoning or other request capabilities.
- `session/list` and `session/lineage` also provide `COMPLETED/INCOMPLETE` committed-boundary facts from the fixed snapshot tail. These indicate only whether a conversational turn closes with final ASSISTANT without ToolCall, not a replacement for `CodeRunOutcome`. Terminal prevents ordinary prompts directly on an `INCOMPLETE` source, enforced by Java Host, not Terminal alone. `/recover` or `/recover --current-model-profile` atomically creates a latest-tip recovery branch through independent `session/recover`, places a fixed draft in the editor stating that workspace must be checked first, unrecorded effects treated as unknown, and missing results must not trigger blind repeated writes, then awaits user confirmation. `run/start` must declare `NORMAL/RECOVERY/DELIVERY_RECOVERY`; the recovery target is consumed after its first new USER commit. Another interruption requires another recovery branch from the new tip. Source remains incomplete, and target closes only after a new final answer commits.
- On the same fixed Session snapshot of at most 100 entries, `session/list` performs one bounded scan of owner-private terminal evidence, projecting the latest `ANSWERED/CHANGES_READY/CHANGES_NEED_VERIFICATION/CHANGES_VERIFICATION_FAILED/DELIVERED/INCOMPLETE/UNKNOWN/FAILED` for each summary. Web/Terminal can display the same Session as a Task/Work Thread organized into Working, Needs you, Ready for review, and Done. This is not a new state table or authoritative Task Runtime; evidence newer than the snapshot version cannot leak into results.
- Before Session/Provider/Runner/Workspace construction each task acquires the JVM/OS file lease corresponding to canonical workspace and retains it until all task-owned resources close. Within the same owner-private catalog, a second process for the same workspace fails fast before opening a model or creating a new Session package. Different workspaces can run concurrently; OS releases leases after Host crashes. This boundary requires no VM, container, database, or background daemon.
- Read/search can execute directly. Each normal run selects one explicit permission policy from `REQUEST_APPROVAL`, `AUTO_REVIEW`, and `FULL_ACCESS`. `REQUEST_APPROVAL` requests exact-call approval for patch, write, and command. `AUTO_REVIEW` automatically admits only structured, workspace-confined patch/write with hash preconditions; command and unknown mutations still require approval. `FULL_ACCESS` uses Host's configured full permissions without prompts. Recovery runs return to `REQUEST_APPROVAL`, preventing recovery from expanding authorization.
- User approval can choose once, process-local Runtime Session, or canonical-workspace PROJECT. Patch can reuse approval within the same boundary; command reuse remains exact by tool name and full argument digest. PROJECT writes only to owner-private Runtime state outside workspace, does not copy through conversation/fork, and cannot be granted by repository content. `/permissions` provides unified inspection/revocation; automatic admission retains actual lifetime receipts. A normal answer without workspace changes closes as `ANSWERED/code.answered`.
- Default Host commands inherit only `JAVA_HOME`, `LANG`, `LC_ALL`, `PATH`, and isolated HOME/TMPDIR settings, not Provider keys. With OCI boundary enabled, workload inherits only `LANG/LC_ALL` and fixed in-container HOME/TMP.
- Custom endpoints require HTTPS by default; only loopback tests may use HTTP.
- Each task Runner allows one Run. Consult the negotiated process capacity. Without OCI, a workspace supporting Git delivery may allow up to eight concurrent Runs, subject to Session and workspace exclusion. Tools execute serially by default. The experimental read batch permits up to four eligible reads concurrently. For coding tasks without OCI, `REQUEST_APPROVAL` and `AUTO_REVIEW` select the local OS sandbox (Seatbelt on macOS, bubblewrap on Linux); `FULL_ACCESS` uses an unconfined host process. The local sandbox restricts writes and denies network access, but it cannot prove cleanup after a host crash. The OCI runner requires a POSIX host filesystem. On native Windows, tasks requiring the local sandbox are rejected before the first model request. With no OCI configured, `PLAN` skips the launcher requirement and retains read, search, context, skill and user-interaction capabilities, but denies workspace mutations and command dispatch under every approval policy. Internal delivery-recovery evidence remains available when continuing a completed task. Configured OCI still undergoes admission checks. Recoverable command execution requires OCI on a supported host. See [execution reliability](EXECUTION_RELIABILITY.md).

This module is assembled and regression-tested through the explicit `managed-product` profile, outside the default SDK Reactor. Like App Server and Terminal, it is outside the current Maven Central SDK publication surface; the relevant release manifest defines exact artifacts and SBOM scope.

### Custom Host policy migration

Custom Hosts must move their business admission checks to `requireRunPolicy(CodeApprovalPolicy, CodeCollaborationMode)` and remove the old `requireRunApprovalPolicy` methods, both the single-parameter and two-parameter signatures. A `LongoCodeProductHost` subclass that overrides the new hook should call `super.requireRunPolicy(...)` to retain the built-in command-runtime checks. Planning still executes the custom business policy before any task is prepared.

App Protocol new-run admission and direct `LongoCodeProductHost.open` reject Host instances that still expose either old public signature, including inherited methods and previously compiled implementations. After this signature check, admission invokes the new hook normally. An identical already-committed input is reconciled without executing the protocol's new-run checks. A separate custom `CodeProductHost` implementation owns policy enforcement at any direct-open API it exposes.

## 2. Configuration and first startup

On first interactive `longo code` (equivalently bare `longo`) in the self-contained macOS product, Terminal completes Provider, model, and reasoning-effort configuration before loading OpenTUI or starting Java Host. Available Providers depend on the product package. DeepSeek's model catalog offers `deepseek-flash` and `deepseek-v4-pro`, retaining the `deepseek-v4-flash` identifier used by existing Sessions.

An explicitly configured absolute `LONGO_CONFIG_DIRECTORY` selects that directory. Default is `$XDG_CONFIG_HOME/longo/config.json`, or `~/.config/longo/config.json` when XDG is unset.

Configuration directory and file permissions are fixed at 0700 and 0600 respectively, both owned by the current user. Saving uses an exclusive temporary file in the same directory, `fsync`, atomic rename, and directory `fsync`. Reject symlinks, unknown fields, unsafe permissions, files larger than 64 KiB, and invalid model IDs. Common schema fields are `schemaVersion`, `provider`, and `model`; DeepSeek additionally saves `deepseekReasoningEffort`, and `openai-compatible` saves `baseUrl` and `wireApi` fixed to `responses`. Java strictly validates field sets per Provider. Configuration never stores API keys.
```bash
longo code
longo configure
longo config show
longo auth login deepseek
longo auth status deepseek
longo auth logout deepseek
longo doctor
longo doctor --json
longo doctor --check-credential
```

macOS credentials use the system Keychain. Login is securely prompted in the TTY by `/usr/bin/security` itself; the key does not appear in argv, Longo configuration, or status output. Lookup, update, and deletion use exact argv without shell. On startup, only the current Provider credentials are read into memory and injected into the Runtime child process. Current non-macOS developer packages have no native credential store and require corresponding API-key environment variables; formal multi-platform releases must integrate the respective OS-native credential stores first. When constructing the Runtime environment, clear supported Provider credential variables first, then inject only the selected key, avoiding exposure of unrelated parent-process credentials.

`longo doctor` is a privacy-safe offline preflight by default. It checks strict configuration, installed Provider packs, workspace, and packaged Runtime. It then retains only configuration and basic process variables recognized exactly by Java Host, removes all real Provider credentials, unknown same-prefix variables, and other parent-process secrets from the child environment, injects a fixed non-authenticating placeholder, and runs initialize, one bounded `session/list`, and shutdown through the real Java Runtime. This validates Java-side workspace, Session, optional OCI, and remaining Host environment without opening Provider handles, starting a model, or making network requests. Default command does not read macOS Keychain; only explicit `--check-credential` checks the selected Provider's stored status, reporting only missing or shape-valid. `--json` emits a fixed schema and `ready` / `attention` / `failed`; failure exits nonzero for installer/support workflows. Doctor does not test online connectivity; online verification remains an explicit paid live gate.

Automation can use the Host environment boundary below. Provider and model must both be present or both absent. Environment selection takes precedence over preferences, and the selected Provider's environment key takes precedence over the system credential store. Partial configuration, cross-Provider key fallback, and supplying keys as CLI arguments are rejected.

Required variables:

| Variable | Meaning |
|---|---|
| `LONGO_PROVIDER` | Accepts only Providers actually installed in the current product; follows Provider packs selected at packaging |
| `LONGO_MODEL` | Provider model ID, at most 256 characters |
| `DEEPSEEK_API_KEY` / `OPENAI_API_KEY` / `OPENAI_COMPATIBLE_API_KEY` / `ZHIPU_API_KEY` / `ANTHROPIC_API_KEY` | Uses only the variable corresponding to the selected installed Provider, no cross-Provider fallback; diagnostics always redact |

Optional variables:

| Variable | Default / constraint |
|---|---|
| `LONGO_WORKSPACE` | Current directory; must already exist |
| `LONGO_SESSION_DIRECTORY` | `XDG_STATE_HOME/longo/sessions`, otherwise `~/.longo/sessions`; may be created, but must be absolute, non-symlink, and owner-only (0700) on POSIX |
| `LONGO_PRODUCT_STATE_FILE` | `~/.longo/code/ui-v2.json`; Java Product Host atomically persists global UI preferences and workspace/session-scoped `PromptPart[]` drafts, rejecting paths inside workspace and symlinks |
| `LONGO_ARTIFACT_DIRECTORY` | Owner-private temporary directory if unset; when set, must be an existing resolvable directory outside workspace, optionally with preseeded `execution-home` cache |
| `LONGO_BASE_URL` | Provider default endpoint; HTTPS, loopback HTTP only for tests |
| `LONGO_MODEL_TIMEOUT_SECONDS` | OpenAI/Anthropic 120, DeepSeek 600; range 1–600 |
| `LONGO_COMMAND_TIMEOUT_SECONDS` | 600; range 1–3600 |
| `LONGO_MAX_OUTPUT_TOKENS` | Non-DeepSeek default 8,192; official DeepSeek default capacity 384,000 with `PROVIDER_MANAGED` budget mode when not explicitly configured, other DeepSeek endpoints default 256,000. Explicit DeepSeek values limited to 1–384,000; other Providers 1–1,000,000. RunLimits independently constrain accumulated output |
| `LONGO_DEEPSEEK_REASONING_EFFORT` | DeepSeek-only, `auto` (default) / `off` / `low` / `high` / `max`; rejected for other Providers |
| `LONGO_CONTEXT_PROJECTION` | `capacity-v1` (default) or experimental `budget-aware-v1` |
| `LONGO_REQUEST_SHAPE` | `canonical-v1` (default) or experimental `stable-task-prefix-v1` |
| `LONGO_READ_BATCH` | `serial-v1` (default) or experimental `parallel-read-batch-v1` |
| `LONGO_VERIFICATION_GUIDANCE` | `product-scope-v2` (default), `accepted-evidence-v1`, `evidence-convergence-v3`, or `evidence-convergence-v4`; v4 specifically constrains repeated verification after new behavior occurs but an old assertion rejects it, and remains an experimental arm |
| `LONGO_AVAILABLE_PROVIDERS` | Installation manifest internally written by trusted distribution launcher, not an end-user extension switch. See `scripts/build-terminal-product-distribution.ts` for the set verified by the current distribution build |
| `LONGO_COMMAND_CONTAINER_RUNTIME` | All-or-none with the next two entries; absolute trusted `docker`/`podman` client path |
| `LONGO_COMMAND_CONTAINER_IMAGE` | Lowercase `registry/name@sha256:<64 hex>`; must already exist in the local engine |
| `LONGO_COMMAND_CONTAINER_PLATFORM` | Explicit `linux/<arch>`, e.g. `linux/amd64` |
| `LONGO_COMMAND_CONTAINER_WORKSPACE_PATH` | `/workspace` (default) or `/testbed`; allowed only with all three container settings |
| `LONGO_COMMAND_CONTAINER_CPUS` / `MEMORY` / `PIDS` | All-or-none; unset uses `OciResourceLimits.defaults()`, explicit values constrained by that type and require complete container configuration |

The runtime/image/platform container variables form one atomic configuration: supplying only a subset fails before Product Host startup. Workspace path cannot appear alone, and all other absolute paths are rejected. Optional artifact directory is separate from workspace to prevent command evidence/cache from contaminating candidate diff; PolyBench preparer uses it to supply the task-image Maven repository and digest-bound frozen Maven settings to Product Host. Complete container configuration selects the closed OCI command runner, fixing `--pull=never --network=none --read-only --cap-drop=ALL --security-opt=no-new-privileges --init`. CPU, memory, and PID use the same bounded `OciResourceLimits`, defaulting to `4`, `12g`, and `1024`; explicit settings cannot exceed its range. Workspace and task-private HOME/TMP are the only writable product bind mounts, with root Git metadata additionally covered by a read-only overlay; env/cid and Docker/Podman connection config/identity are never mounted into workload. Host startup pins local Unix or loopback Podman Machine connections, using a bidirectional random sentinel to prove daemon and Host share the same workspace. Each container must obtain a 64-character ID. Workload fixes non-interactive/read-only Git inspection environment, and OCI command v5 enforces `MAVEN_OPTS=-Duser.home=/home/longo` to prevent Maven writing into workspace because of the passwd HOME associated with Host UID. The original container ID is persisted before start. Cleanup requires an exit receipt when start may have been issued, non-force removal and a successful empty listing for that ID. Unconfirmed cleanup keeps the workspace occupied and the task outcome UNKNOWN.

### 2.1 Product Artifact ingress

Large pastes in Web Composer, and UTF-8 text, logs, and reports entering through file selection, drag-and-drop, or clipboard files, transfer through staging. Original text is not inlined into Lexical, Product state, App Protocol events, or Session. All four inputs use the same Renderer staging seam. Drag-and-drop supplies only accessible interaction state; it does not read local paths or create another Browser file authority. Renderer uploads through `product/artifact/stage` in chunks up to 256 KiB. Java creates an owner-private store outside workspace at `artifacts/<workspace-digest>/` alongside `LONGO_PRODUCT_STATE_FILE`. Objects are capped at 16 MiB, text Step aggregate is separately negotiated at 2 MiB, and each workspace permits at most 256 MiB, 256 objects, and 16 active uploads. All IDs/URIs are randomly issued by Host; chunk metadata and offsets cannot drift. Before commit, recheck size, SHA-256, strict UTF-8/NUL, and file identity. Metadata/data are individually published atomically with directory fsync. Symlink, broad permissions, tampering, stale uploads, and orphans fail closed or undergo bounded cleanup.

On submission `ProductPromptResolver` does not trust Browser attachment metadata: it rereads and compares URI/ID/kind/label/media type/bytes/preview/scope/digest, then places Java provenance `uri#sha256` into standard USER message metadata. Existing Harness `ContextContributor` collects all Java-signed USER attachment manifests from the current authoritative conversation at each Step, deduplicates by URI, and materializes up to 32 objects / 2 MiB of untrusted text Context. Ordinary follow-up does not implicitly remove earlier attachments; original text is not written into Session. After another full validation, submission extends retention to the 30-day Session window so long tasks and bounded resume do not inherit the 24-hour draft expiry. It also marks retained objects, preventing subsequent draft deletion of objects referenced by a Step. For an unsubmitted object removed from Composer, call `product/artifact/delete`. Image/binary currently supports only safe staging/read/delete; unsupported content is explicitly rejected on submission.

This path neither reuses execution-evidence `ArtifactStore` nor adds an Agent/Tool/Session state machine. It establishes that Product ingress belongs to Product Host and Step materialization to Harness composition, with causal Runtime and Durable unchanged.

### 2.2 Agent Skills discovery, snapshots, and activation

Product Host follows Agent Skills progressive disclosure: catalog exposes only name/description/version/scope/package digest/resource count. Complete `SKILL.md` body enters the current causal view only after user selection or model `load_skill`. Default roots in descending priority are:

```text
<workspace>/.longo/skills
<workspace>/.agents/skills
~/.longo/skills
~/.agents/skills
```

Discovery scans only direct subdirectories of roots with a hard cap of 512 entries per root. Invalid packages are not silently ignored: catalog coverage becomes `PARTIAL` with `INVALID_PACKAGE`. Same-name Skills use project-over-user precedence. Protocol search returns at most 100 entries, binding reference identity to name, package digest, and scope. Java rediscovers and revalidates identity at submission, so Browser labels, digests, or expired candidates never become authority.

After explicit selection, Product Host saves an instruction-only snapshot outside workspace at owner-private `skill-context/<workspace-digest>/snapshots`, using atomic write, fsync, and JVM/OS locking. Each snapshot binds instruction SHA-256 and package digest; at most 256 snapshots are retained. Thus, even if the source Skill changes or is deleted, a submitted USER prompt's instruction body can be stably reconstructed on Session Resume. Supporting resources are not copied; reads fail deterministically on source-package drift and require user reselection instead of mixing old instructions with new scripts/references. Each prompt can explicitly activate at most eight Skills, with instruction aggregate capped at 2 MiB. Ordinary later prompts do not silently inherit the previous explicit selection.

After seeing catalog metadata, the model can call `load_skill(name, packageDigest)`. A successful ToolResult carries causal binding, after which `read_skill_resource` appears. Resource must be a regular UTF-8 file in the current active package other than `SKILL.md`, without following symlinks, at most 64 KiB per read, and returned only after full package digest and file identity are checked before/after reading. `scripts/` is just readable resource content; actual execution still passes through ordinary Tool, Effect, Governance, and Approval boundaries. The official [client integration guide](https://agentskills.io/client-implementation/adding-skills-support) and [specification](https://agentskills.io/specification) serve only as compatibility specifications; Longo defines activation, snapshot binding and permissions for its own Skill integration.

If none of the four roots contains a valid Skill, Product Host registers no Skill contributor/tool provider with Harness, leaving the minimal same-model baseline unchanged. Installing project/user Skills is explicitly opt-in. Before beating the minimal baseline on real held-out same-model tasks, the product must not ship a default Skill pack, automatically choose Skills, or promote them to default Harness capability.

Headless/CI example:

```bash
export LONGO_PROVIDER=deepseek
export LONGO_MODEL=deepseek-v4-pro
export LONGO_DEEPSEEK_REASONING_EFFORT=max
# Inject the rotated key from an external secret manager; do not put it in source, .env or argv.
export DEEPSEEK_API_KEY="$(your-secret-manager read deepseek)"
export LONGO_WORKSPACE="$PWD"
# Ordinary interactive use needs no VM or container. For unattended isolation or evaluation, supply
# an existing OCI engine. The product does not provision VMs. Use an immutable image digest.
# export LONGO_COMMAND_CONTAINER_RUNTIME=/absolute/path/to/docker
# export LONGO_COMMAND_CONTAINER_IMAGE='registry.example/evaluator@sha256:<64-lowercase-hex>'
# export LONGO_COMMAND_CONTAINER_PLATFORM=linux/amd64
# Omit this for ordinary projects using /workspace; the official task-image trial uses:
# export LONGO_COMMAND_CONTAINER_WORKSPACE_PATH=/testbed
# export LONGO_ARTIFACT_DIRECTORY=/prepared/task/agent-artifacts
/path/to/longo-code/longo
```

Terminal resolves `runtime/bin/longo-app-server` next to itself, so product-package users do not separately install Java, Node, or Bun. Source development can still supply an exact executable path via `--runtime-command`, without a shell.

## 3. Build and verification

Building requires Maven, Bun 1.3.14, and `unzip`. The `local` distribution gate requires the actually selected JDK 17; `managed` requires JDK 21 or newer, both validated by `scripts/product-execution-mode.ts`. The output directory must not exist:

```bash
sh scripts/build-terminal-product-distribution.sh /tmp/longo-code
sh scripts/verify-terminal-product-distribution.sh
# Optionally promote only after all checks pass, under an existing parent directory:
sh scripts/verify-terminal-product-distribution.sh /absolute/new/longo-code
# Archive the promoted, digest-complete directory without overwriting; verify after extraction:
sh scripts/package-terminal-product-release.sh \
  /absolute/new/longo-code /absolute/new/longo-code-darwin-arm64.tar.gz
```

Current commands, inputs, and thresholds are defined by `scripts/verify-terminal-product-distribution.sh`.

| Verification area | Required facts |
|---|---|
| Artifact integrity | Exact file set, checksum, SBOM, launcher manifest, required Provider factories, and bundled Runtime independent of user Java/Node/Bun |
| Configuration and credentials | Configuration directory/file 0700/0600, no credential-shaped fields; reject symlink, wrong ownership, and permissions; credentials absent from argv, logs, Session, and ordinary configuration |
| Client and JVM | Selected Maven product graph, TypeScript/Terminal types and unit tests, and actual JVM cross-language gates; compilation cannot substitute for process communication and shutdown |
| Offline diagnostics | `longo doctor --json` completes initialize, `session/list`, and shutdown with fixture credentials; missing credentials show attention without reading real user Keychain or making model requests |
| Task loop | Actual Product Host, independent workspace, approval, read/patch/command, independent project verification, and distinction between ANSWERED and verified delivery |
| Session recovery | Cross-process list/selection/history display, restoring persisted current model profile, and forking from committed turn; incomplete execution continues only through explicit recovery |
| Permissions and uncertainty | PROJECT and SESSION grant lifetime, revocation, duplicate operations, Host crash, original workspace occupation, and UNKNOWN without blind replay |
| Terminal experience | Multi-turn, exact multiline input, bracketed paste, control-character and length bounds, disambiguatable IDs, and paged artifact integrity; separate platform checks for tmux/IME/clipboard |
| Resource budgets | First frame, initialization, Terminal/JVM RSS and CPU across repeated new processes; idle CPU uses 10-second windows per round and retains combined p50 <1% threshold |

Verification script moves the candidate directory to the specified location only after all required checks pass and complete reports are saved.

## 4. Implementation boundaries and release limitations

### Session and model profiles

Product catalog metadata and transcript reside in the same owner-private package, with ID bound to canonical workspace. A new package is fully constructed in separate staging before publication; forking never rewrites source transcript. Explicit retries with the same source, target, and selection intent remain idempotent. Reuse of target with different lineage or mode, corrupt entries, symlinks, non-owner-only directories, and scan-limit violations are rejected.

Sessions record their creation origin. `ROOT` denotes new creation, `INHERIT` a fork inheriting source profile, and `CURRENT` a fork selecting Host's current profile. Historical forks must specify an existing turn boundary that ends with final ASSISTANT without ToolCall. Credentials, endpoint, timeout, and execution-machine configuration come from the current process.

Context projection retains original private continuation when provider/protocol/model match; otherwise it uses the neutral projection defined by that adapter, without modifying original messages or persisted logs. Display pages export only USER and final ASSISTANT, not system/context, ToolCall/Tool result, Provider continuation, or internal metadata/run identity. Pagination is bounded by 32 KiB UTF-8 per item, 256 KiB per page, and 512 items, with control characters sanitized.

CLI-copyable IDs are at most 160 characters, limited to letters, digits, and `_ . : / -`. App Protocol still retains opaque IDs; other clients are unaffected by this CLI display constraint.

### Containers and verification results

Optional command-container configuration selects the OCI backend. It requires pinned image digest, explicit runtime/platform, workspace binding, and Host-only control; Provider credentials are not forwarded. Unconfirmed cleanup is not reported as successful settlement. `LONGO_COMMAND_CONTAINER_WORKSPACE_PATH` accepts only `/workspace` or `/testbed` and requires the remaining container settings. Ordinary interactive product requires no VM or container and neither creates nor manages VMs.

Synthetic executables, controlled Provider SSE, real containers, and real online models establish different boundaries. Task success can be reported only when the original task's independent verifier, current changed-path contract, and Runtime settlement agree. `ANSWERED`, patch generation, process exit 0, or one container probe cannot replace verified code delivery. Token/cost and field completeness derive from actual Runtime facts; missing values remain unknown rather than fabricated zero.

Provider integration and fault verification follow [Provider Conformance Contract](PROVIDER_CONFORMANCE.md); see [HarnessBench](HARNESSBENCH.md) for model-quality methodology.

### Before formal release

- Complete online requests and frozen real-task-set verification with dedicated rotatable credentials for each declared supported Provider.
- Docker, native Linux rootless/rootful, cgroup/SELinux, cross-platform OCI conformance, plus discovery and reclamation of residual containers by label after Host crash.
- At least three real JVM repositories, 30 tasks, and same-model paired minimal/full comparisons.
- Installation, upgrade, uninstallation, signing/notarization, and reproducible artifacts for the same macOS/Linux/Windows candidate.
- tmux, IME, clipboard, and resize platform matrix.
- 24-hour process soak, malicious-repository evaluation, independent security review, and a second product consumer.

Current committed-boundary explicit branch recovery is not automatic continuation from arbitrary Provider/approval/Tool intermediate states and does not provide generic automatic reconciliation of external effects. Any stronger commitment requires separate implementation and fault evidence.
