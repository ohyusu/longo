# 第一方 Coding 产品宿主与开发者分发

[English](PRODUCT_HOST.md) | 简体中文

> 本文说明 Developer Preview 的产品宿主、配置与分发边界。模型质量、真实平台运行、签名和公证须针对实际候选分别验证；源码配置和测试入口不等于正式发布资格。

## 1. 产品边界

`longo-product-host` 提供 App Server 使用的 `CodeProductHost` 实现。它装配运行时、代码工作区、模型适配器和 App Protocol，为桌面、Web 及终端客户端提供执行服务。Core 不依赖具体模型服务、终端或产品打包逻辑。

交互式 Terminal TUI 当前消费原 App run/session 入口。启用 Session authority 的产品运行时会在 TUI
进入 READY 前引导用户使用 `longo --web`；产品 Session 会话界面由 Web / Desktop 提供。
下文涉及 TUI 的能力只适用于原 App 入口，不构成共同 Session authority 的 TUI 支持声明。

- Host 从已安装的第一方 Provider factory 发布可用集合。当前分发构建要求 `deepseek`、`openai`、
  `openai-compatible`、`zhipu`；Anthropic 仍属可选生态桥接 pack，不在该分发清单中。Terminal 与 Host
  根据可信启动器提供的安装清单校验选择，用户配置不能扩大已安装能力；各 Provider 保留独立 identity 与密钥命名空间。
  Java Host 只接收进程环境这一条边界；自包含终端在启动 Host 前从严格配置和操作系统凭据库解析选择，
  仅把所选 Provider 的凭据注入子进程内存；headless/CI 仍由外部 secret manager 显式注入环境；
- DeepSeek 使用第一方 direct indexed-SSE adapter：JDK 17 `HttpClient`、严格 UTF-8/SSE reader 和有界
  解析执行器均由产品直接拥有，不经过会丢失扩展字段的通用 stream merger；该 adapter 不依赖 OpenAI SDK。
  DeepSeek 默认 `reasoning_effort=auto`，具体请求由已发布档案与 adapter 合同决定，`max` 需要显式选择。工具轮的私有
  `reasoning_content` 与可见正文分离、随 ToolCall 原子持久化并在下一请求完整回送；最终回答的 reasoning
  丢弃，不进入 TUI、普通事件或诊断；
- OpenAI pack 直接把官方 Java SDK 的 Responses API 映射到 `AgentModel`，保留 exact ToolCall ID、
  加密 reasoning/response output item 的无状态 continuation、structured output、response identity 与显式 usage；SDK transport
  retry 固定为 0，Tool loop、failure truth 和 Session 仍由 Longo 的 Java Host 拥有。Anthropic 通过可选的 Spring bridge 接入；
- 进程启动时完整校验环境、workspace 与 OCI 配置，但只在每次 `run/start` 打开全新任务时构造已选
  Provider。每个任务单独持有并关闭 Runner、Workspace 与 Provider handle。进程生命周期内最多接纳 256 个任务。
- 在截止时间内，宿主对没有响应标识的指定已知瞬态失败最多尝试三次，包括 DeepSeek 的部分连接失败，以及 DeepSeek、OpenAI 与兼容端点的 HTTP 429。启用单次派发计费后，重试由计费层负责。超时和输出 token 上限有界。每次调用把终止种类、稳定错误码、是否已流出事件、
  是否观察到 response identity 与调用方取消事实投影到实时 `provider/call`、Review 和可恢复 Run evidence，
  不保留 Provider 错误正文或 response ID，也不因诊断结果隐藏重试；
- 产品在每次 Provider 调用前检测连续的已知无进展工具轮：只有工具名、canonical arguments、outcome、
  disposition、error code 和实际 structured/text result 全部相同才累计；第 3 次提示换策略，第 5 次要求
  停止。提示只进入当次模型视图，不写入 Session；`UNKNOWN` 不参与判断；
- DeepSeek 产品按其 1M context 和配置的最大输出预算，对旧 ToolResult 做无模型调用的机械投影：最近
  两份结果、所有 `UNKNOWN`、ToolCall 与私有 reasoning continuation 保持完整；旧结果用长度、SHA-256 和
  Unicode-safe 首尾预览替代。完整原文继续保留在本地 Session，投影不产生隐藏 token/费用；
- 每次 `run/start` 打开 workspace 时捕获一次有界、确定性的 repository `AGENTS.md` 快照；root 适用于整个
  项目，nested 只适用于其目录子树且 deeper scope 优先。内容经严格 UTF-8、no-symlink、读取前后文件身份和
  64 KiB/文件、256 KiB aggregate 等门禁后，以 `UNTRUSTED / EPHEMERAL` ContextSource 进入 Provider 视图，
  不升级为 System instructions、不写入 Session；任一缺口都生成显式 incomplete manifest；
- Agent Skills 复用 `longo-skills` 的标准 `SKILL.md` parser/package digest，不建立 Product DSL。
  Java 按 `.longo/skills`、`.agents/skills` 的 project/user roots 发现 metadata，project 同名覆盖 user；
  Browser 只能选择 Java-issued identity。显式 prompt selection 只作用于当前 USER prompt，模型可用只读
  `load_skill` 渐进激活；instruction body 作为 untrusted Context 注入，`allowed-tools` 永远不授予权限。
  supporting resource 只在激活后按 package-relative path 有界读取并复核完整包摘要；scripts 不自动执行；
- workspace 必须已存在并解析为真实路径；
- Composer 的 `@file/@directory` 搜索与文件预览由 `longo-code` 的同一 Java 只读
  `WorkspaceReferenceService` 提供，和 model-facing discovery 共用 canonical path、root/nested
  `.gitignore` snapshot、稳定排序、`COMPLETE/PARTIAL` coverage 与资源上限。搜索 identity 只是
  Java-derived path/kind 绑定，不是授权 token；提交和预览都会重新复核 path、kind、符号链接、大小与当前
  digest。预览只接受严格 UTF-8 文本，拒绝 NUL/binary，按 byte/line window 返回，并在读取前后复核文件
  identity；Browser 不读取 host path，Product 浏览也不生成 Agent Tool event 或 workspace evidence；
- 每个终端任务默认使用持久 Session；省略 ID 时客户端生成新 ID，显式 ID 会从同一文件日志恢复后继续追加；
  Java Host 以 canonical workspace 绑定 owner-private Session package（catalog 格式由 `ProductSessionCatalogMetadata.FORMAT_VERSION` 唯一规定），提供倒序、有界的项目
  会话摘要、最新 tip 或显式已完成历史回合的原子分叉、独立父闭包 family 读取，以及固定快照上的隐私安全展示页；展示页只含 USER 与无 ToolCall
  的最终 ASSISTANT，明确排除 system/context/tool/private continuation，并执行 Unicode 消毒和 UTF-8/page
  上界；`--continue`、启动
  `--resume` 与 TUI `/resume` 搜索选择器均消费这一边界；READY 状态下的 `/new` 可在不重启 Runtime 的情况下
  选择全新安全 ID 并清空 disposable view，`/fork` 则保留已验证视图并选择精确继承档案的新分支；改变偏好后
  可显式使用 `/fork --current-model-profile`，复制同一 committed tip 但只让新 package 绑定 Host 当前档案；
  `/history` 会标出最终助手消息的 `vN`，`/fork --at N` 从该精确历史回合创建分支，并可与当前档案选项组合；
  `/branches [query]` 从独立 `session/lineage` 读取当前 root family，始终保留所选 Session 的完整祖先路径，
  不从最近 100 条摘要伪造树。跨档案
  执行时，旧 provider/protocol/model 绑定的私有 Tool continuation 仍逐字保留在 Session，但在目标 Provider
  视图中替换为明确的中性 continuation；工具调用/结果不变，旧模型私有 reasoning 不发送给新模型。文件日志只保存会话事实，
  不参与 Coding 任务成功判定；
- 会话分别保存创建时和当前使用的模型档案，字段包括 Provider、模型、推理强度、最大输出 token 数和输出预算模式。普通运行未指定新档案时，继续使用当前档案。空会话或上一回合已完成时，可以显式选择新档案；Host 先清除与旧模型关联的工具调用缓存，再写入当前档案。创建时的档案和分叉来源保留。恢复未完成的回合时继续使用原档案。
- Java `ProductModelCatalog` 根据已安装的 Provider、可用凭据和模型发现结果提供可选档案。终端列表可按 Provider、模型与模式搜索。DeepSeek 的内建模型为 `deepseek-flash` 和 `deepseek-v4-pro`，推理强度为 `auto/off/low/high/max`。其他模型可由配置或发现结果提供。持久默认只决定默认选中项，不改变目录顺序。Desktop/Browser Composer
  只能提交 Host 发布的 profile ID，不能自行拼接 model 或 reasoning；OpenAI-compatible endpoint 只使用该 endpoint 的
  已选模型与 discovery snapshot，模型 identity 本身不证明 reasoning 或其他请求能力。
- `session/list` 与 `session/lineage` 还从固定快照尾部给出 `COMPLETED/INCOMPLETE` committed-boundary 事实；
  它只表示对话回合是否以无 ToolCall 的最终 ASSISTANT 闭合，不替代 `CodeRunOutcome`。Terminal 禁止对
  `INCOMPLETE` 源直接提交普通 prompt；该规则由 Java Host 而非仅 Terminal 强制。`/recover` 或
  `/recover --current-model-profile` 通过独立 `session/recover` 原子创建 latest-tip recovery branch，
  将“先检查 workspace、未记录效果视为 unknown、不得因结果缺失盲目重复写”的固定草稿放进编辑器，并等待
  用户确认。`run/start` 必须声明 `NORMAL/RECOVERY/DELIVERY_RECOVERY`；恢复 target 在首个新 USER 提交后即消费，若再次中断
  必须从新 tip 创建另一 recovery branch。源保持不完整，目标只有在新最终回答提交后才闭合；
- `session/list` 在同一个最多 100 条的固定 Session 快照上，对 owner-private terminal evidence 做一次有界扫描，
  为每条摘要投影最近的
  `ANSWERED/CHANGES_READY/CHANGES_NEED_VERIFICATION/CHANGES_VERIFICATION_FAILED/DELIVERED/INCOMPLETE/UNKNOWN/FAILED`。
  Web/Terminal 可据此把同一 Session 显示成 Task/Work Thread，并组织为 Working、Needs you、Ready for review、
  Done；这不是新的状态表或权威 Task Runtime，超过快照版本的 evidence 不能泄漏进结果；
- 每个任务在 Session/Provider/Runner/Workspace 构造前取得 canonical workspace 对应的 JVM/OS 文件租约，并
  持有到全部 task-owned 资源关闭。同一 owner-private catalog 中，同 workspace 第二进程会在模型打开和新
  Session package 创建前 fail fast；不同 workspace 可并行，Host 崩溃由 OS 释放租约。该边界不需要 VM、
  容器、数据库或后台 daemon；
- read/search 可直接执行；每次普通运行从 `REQUEST_APPROVAL`、`AUTO_REVIEW`、`FULL_ACCESS` 中选择一个
  明确权限策略。`REQUEST_APPROVAL` 对 patch、write 和 command 请求 exact-call 批准；`AUTO_REVIEW` 只自动
  放行结构化、workspace-confined 且带哈希前置条件的 patch/write，command 与未知 mutation 仍需批准；
  `FULL_ACCESS` 使用 Host 已配置的完整权限且不弹窗。恢复运行固定回到 `REQUEST_APPROVAL`，不能借恢复扩大授权；
- 用户批准可选择 once、process-local Runtime Session 或 canonical-workspace PROJECT：patch 可在相同边界复用，
  command 仍只按工具名和完整参数摘要精确复用；PROJECT 仅写入 workspace 外 owner-private 运行时状态，
  不随 conversation/fork 复制，仓库不能自授予权限。`/permissions` 统一检查/撤销，自动放行保留实际 lifetime
  回执；无 workspace 修改的正常回答以 `ANSWERED/code.answered` 闭合；
- 默认 Host command 仅继承 `JAVA_HOME`、`LANG`、`LC_ALL`、`PATH` 以及隔离的 HOME/TMPDIR 设置，
  不继承 Provider 密钥；启用 OCI boundary 后 workload 只继承 `LANG/LC_ALL` 与容器内固定 HOME/TMP；
- 自定义 endpoint 默认必须为 HTTPS，只有 loopback 测试可使用 HTTP；
- 每个任务的 Runner 同时运行一个 Run。进程容量以协商结果为准。未配置 OCI 且工作区支持 Git 交付时，最多可并发八个 Run，仍须遵守会话与工作区互斥约束。工具默认串行。实验性只读批次允许最多四个符合条件的读取并发执行。未配置 OCI 的编码任务中，`REQUEST_APPROVAL` 和 `AUTO_REVIEW` 使用本地操作系统沙箱（macOS 上的 Seatbelt、Linux 上的 bubblewrap）；`FULL_ACCESS` 使用不受隔离的宿主进程。本地沙箱限制文件写入并禁止联网，但无法证明宿主崩溃后的清理完成。OCI 后端要求宿主使用 POSIX 文件系统。原生 Windows 会在首次模型请求前拒绝需要本地沙箱的任务。未配置 OCI 时，`PLAN` 无须检查命令运行器，保留读取、搜索、上下文、技能及用户交互能力，但在所有审批策略下均禁止修改工作区或派发命令。接续已完成任务时仍保留内部交付恢复证据。已配置的 OCI 仍须通过准入检查。要支持命令执行恢复，需在受支持的宿主上使用 OCI。详见[执行可靠性](EXECUTION_RELIABILITY.zh.md)。

该模块通过显式 `managed-product` profile 装配与回归，不在默认 SDK Reactor 中。它与 App Server、Terminal 一样不进入当前 Maven Central SDK 发布面；具体制品与 SBOM 范围由对应发布清单决定。

### 自定义 Host 准入策略迁移

自定义 Host 必须把业务准入检查迁移到 `requireRunPolicy(CodeApprovalPolicy, CodeCollaborationMode)`，并移除旧 `requireRunApprovalPolicy` 的单参数和双参数方法。`LongoCodeProductHost` 子类覆盖新钩子时，应调用 `super.requireRunPolicy(...)` 保留内置命令运行器检查。规划模式仍须在准备任务前执行自定义业务策略。

App Protocol 的新 Run 准入与直接 `LongoCodeProductHost.open` 会拒绝仍暴露任一旧 public 签名的 Host，包括继承的方法和已编译的旧实现。签名检查通过后，准入仍正常调用新钩子。内容相同且已提交的输入仍通过协议重放对账返回，不重新执行新 Run 准入检查；独立实现的自定义 `CodeProductHost` 需自行在其直接开放的 open API 上执行准入策略。

## 2. 配置与首次启动

自包含 macOS 产品首次交互运行 `longo code`（裸 `longo` 同义）时，终端在加载 OpenTUI 和启动 Java Host 之前完成 Provider、model 与推理强度配置。可选 Provider 由当前产品包决定；DeepSeek 模型目录提供 `deepseek-flash` 与 `deepseek-v4-pro`，并保留已有 Session 使用的 `deepseek-v4-flash` 标识。

显式设置绝对路径 `LONGO_CONFIG_DIRECTORY` 时使用指定目录。默认写入 `$XDG_CONFIG_HOME/longo/config.json`；未设置 XDG 时为 `~/.config/longo/config.json`。

配置目录固定 0700、文件固定 0600，且都必须属于当前用户。保存采用同目录独占临时文件、`fsync`、原子 rename 与目录 `fsync`；拒绝符号链接、未知字段、非安全权限、超过 64 KiB 的文件和无效 model ID。配置 schema 的公共字段为 `schemaVersion`、`provider`、`model`；DeepSeek 另保存 `deepseekReasoningEffort`，`openai-compatible` 另保存 `baseUrl` 和固定为 `responses` 的 `wireApi`。字段集合由 Java 按 Provider 严格校验，配置不保存 API key。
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

macOS 凭据使用系统 Keychain。登录由 `/usr/bin/security` 自己在 TTY 中安全提示；密钥不出现在 argv、
Longo 配置或状态输出。查找、更新、删除均使用精确 argv 且不经过 shell；启动时只把当前 Provider
凭据读取到内存并注入 Runtime 子进程。当前非 macOS 开发包尚无原生凭据库，必须使用对应 API-key 环境
变量；正式多平台发布须先分别接入系统原生凭据库。构造 Runtime 环境时先清除受支持的 Provider 凭据变量，
再只注入当前选择的一把，避免父进程中无关凭据扩大暴露面。

`longo doctor` 是默认隐私安全的离线预检。它检查严格配置、已安装 Provider pack、workspace 与打包
Runtime；随后只保留 Java Host 精确识别的配置与基础进程变量，从子进程环境移除所有真实 Provider
凭据、未知同前缀变量和其余父进程 secret，注入固定不可认证占位值，并让真实 Java
Runtime 完成 initialize、一次有界 `session/list` 和 shutdown。该路径会验证 Java 端的 workspace、Session、
可选 OCI 及其余 Host 环境，但不会打开 Provider handle、启动模型或发起网络请求。默认命令不读取 macOS
Keychain；只有用户显式指定 `--check-credential` 才检查所选 Provider 的存储状态，报告只包含 missing 或
shape-valid。`--json` 输出固定 schema 和 `ready` / `attention` / `failed`，失败返回非零，适合安装器和支持
流程。doctor 不测试在线连通性；在线验证仍属于显式付费 live gate。

自动化可用下面的 Host 环境边界。Provider 与 model 必须全有或全无；环境选择优先于偏好，所选
Provider 的环境密钥优先于系统凭据库。任何半配置、跨 Provider 密钥回退或把密钥作为 CLI 参数的做法
都会被拒绝。

必填变量：

| 变量 | 含义 |
|---|---|
| `LONGO_PROVIDER` | 只接受当前产品实际安装的 Provider；以打包时选择的 Provider pack 为准 |
| `LONGO_MODEL` | Provider model ID，最多 256 字符 |
| `DEEPSEEK_API_KEY` / `OPENAI_API_KEY` / `OPENAI_COMPATIBLE_API_KEY` / `ZHIPU_API_KEY` / `ANTHROPIC_API_KEY` | 只使用所选且已安装 Provider 对应的变量，不跨 Provider 回退；诊断字符串始终脱敏 |

可选变量：

| 变量 | 默认值 / 约束 |
|---|---|
| `LONGO_WORKSPACE` | 当前目录；必须是已存在目录 |
| `LONGO_SESSION_DIRECTORY` | `XDG_STATE_HOME/longo/sessions`，否则 `~/.longo/sessions`；可新建，但必须是绝对、非 symlink 路径，POSIX 上必须为 owner-only（0700） |
| `LONGO_PRODUCT_STATE_FILE` | `~/.longo/code/ui-v2.json`；Java Product Host 原子持久化全局 UI 偏好与 workspace/session-scoped `PromptPart[]` 草稿，拒绝 workspace 内路径与 symlink |
| `LONGO_ARTIFACT_DIRECTORY` | 未配置时使用 owner-private 临时目录；配置时必须是已存在、可解析且位于 workspace 外的目录，可预置 `execution-home` cache |
| `LONGO_BASE_URL` | Provider 默认 endpoint；HTTPS，loopback HTTP 仅测试 |
| `LONGO_MODEL_TIMEOUT_SECONDS` | OpenAI/Anthropic 120，DeepSeek 600；范围 1–600 |
| `LONGO_COMMAND_TIMEOUT_SECONDS` | 600；范围 1–3600 |
| `LONGO_MAX_OUTPUT_TOKENS` | 非 DeepSeek 默认 8,192；官方 DeepSeek 默认容量 384,000，未显式配置时使用 `PROVIDER_MANAGED` 预算模式，其他 DeepSeek endpoint 默认 256,000。DeepSeek 显式值限 1–384,000，其他 Provider 的配置边界为 1–1,000,000；RunLimits 独立约束累计输出 |
| `LONGO_DEEPSEEK_REASONING_EFFORT` | DeepSeek 专用，`auto`（默认）/ `off` / `low` / `high` / `max`；其他 Provider 配置即拒绝 |
| `LONGO_CONTEXT_PROJECTION` | `capacity-v1`（默认）或实验性 `budget-aware-v1` |
| `LONGO_REQUEST_SHAPE` | `canonical-v1`（默认）或实验性 `stable-task-prefix-v1` |
| `LONGO_READ_BATCH` | `serial-v1`（默认）或实验性 `parallel-read-batch-v1` |
| `LONGO_VERIFICATION_GUIDANCE` | `product-scope-v2`（默认）、`accepted-evidence-v1`、`evidence-convergence-v3` 或 `evidence-convergence-v4`；v4 专门约束“新行为已发生但旧断言拒绝它”后的重复验证，仍是实验臂 |
| `LONGO_AVAILABLE_PROVIDERS` | 可信发行启动器内部写入的安装清单；不是终端用户的扩展开关。当前分发构建校验的集合见 `scripts/build-terminal-product-distribution.ts` |
| `LONGO_COMMAND_CONTAINER_RUNTIME` | 与下面两项全有或全无；绝对可信 `docker`/`podman` client path |
| `LONGO_COMMAND_CONTAINER_IMAGE` | lowercase `registry/name@sha256:<64 hex>`；必须已在本地 engine 中 |
| `LONGO_COMMAND_CONTAINER_PLATFORM` | 显式 `linux/<arch>`，例如 `linux/amd64` |
| `LONGO_COMMAND_CONTAINER_WORKSPACE_PATH` | `/workspace`（默认）或 `/testbed`；仅在三项 container 配置完整时允许 |
| `LONGO_COMMAND_CONTAINER_CPUS` / `MEMORY` / `PIDS` | 三项全有或全无；未配置时使用 `OciResourceLimits.defaults()`，显式值受该类型的范围约束，且需要完整 container 配置 |

runtime/image/platform 三项 container 变量作为一个原子配置：只给任意一项会在 Product Host 启动前失败；
workspace path 不能单独出现，且其他绝对路径一律拒绝。可选 artifact directory 与 workspace 分离，避免
command evidence/cache 污染 candidate diff；PolyBench preparer 用它把 task-image Maven repository 与
digest-bound frozen Maven settings 交给 Product Host。完整 container 配置选择关闭式 OCI command runner，
固定 `--pull=never --network=none --read-only --cap-drop=ALL --security-opt=no-new-privileges --init`；
CPU、memory 与 PID 使用同一有界 `OciResourceLimits`，默认分别为 `4`、`12g`、`1024`，显式配置不得越过其范围。
workspace、task-private HOME/TMP 是唯一可写产品 bind mount，workspace 根 Git metadata 另以只读 overlay 覆盖；env/cid 与
Docker/Podman connection config/identity 不会挂进 workload。Host 启动时固定 local unix 或 loopback
Podman Machine 连接，并以双向随机 sentinel 证明 daemon 与 Host 共享同一 workspace。每个容器必须取得
64 位 ID；workload 固定 non-interactive/read-only Git inspection 环境，OCI command v5 强制
`MAVEN_OPTS=-Duser.home=/home/longo`，防止 host UID 对应 passwd HOME 使 Maven 写入 workspace；
原容器 ID 在启动前持久化。若已可能发出启动请求，清理须先取得退出凭证，再非强制删除，并确认按原 ID 查询的容器列表为空。清理未确认时工作区仍被占用，任务结果保持 UNKNOWN。

### 2.1 Product Artifact ingress

Web Composer 的大段 paste，以及通过文件选择、拖放或剪贴板文件进入的 UTF-8 文本、日志和报告通过暂存区传输。原文不会内联进
Lexical、Product state、App Protocol event 或 Session。四种入口共用同一个 Renderer staging seam；拖放只提供
可访问的交互状态，不读取本机路径、不另建 Browser 文件权威。Renderer 用
`product/artifact/stage` 按最多 256 KiB chunk 上传，Java 在
`LONGO_PRODUCT_STATE_FILE` 同级的 `artifacts/<workspace-digest>/` 建立 workspace 外、owner-private
store；对象最多 16 MiB，文本 Step aggregate 另协商为 2 MiB，单 workspace 最多 256 MiB、256 个 object 和 16 个 active upload。所有 ID/URI 都是
Host 随机签发，chunk metadata 与 offset 不可漂移，commit 前复核 size、SHA-256、严格 UTF-8/NUL 和文件身份，
metadata/data 分别原子发布并带目录 fsync；symlink、宽权限、tamper、stale upload 和 orphan 都 fail closed 或
有界清理。

提交时 `ProductPromptResolver` 不信任 Browser attachment metadata：它重新读取、比对 URI/ID/kind/label/
media type/bytes/preview/scope/digest，再把 `uri#sha256` Java provenance 放入标准 USER message metadata。已有
Harness `ContextContributor` 在每个 Step 从当前权威 conversation 收集全部 Java-signed USER attachment
manifest、按 URI 去重，并物化最多 32 个/2 MiB 的 untrusted text Context；普通 follow-up 不会让旧附件
隐式消失，正文也不写入 Session。提交会在再次完整校验后把 retention 延长到 30 天 Session window，使长任务与
有界 resume 不会继承 24 小时 draft expiry；同时标记 retained，后续 draft delete 不得删除已被 Step 引用的
对象。尚未提交的对象从 Composer 移除时调用 `product/artifact/delete`。image/binary
目前只允许安全 staging/read/delete，不支持的内容在提交时明确拒绝。

这条链路不复用 execution evidence `ArtifactStore`，也不新增 Agent/Tool/Session 状态机。它验证了 Product
ingress 属于 Product Host，Step 物化属于 Harness composition，而 causal Runtime 与 Durable 无需改变。

### 2.2 Agent Skills discovery、snapshot 与激活

Product Host 遵循 Agent Skills 的 progressive disclosure 边界：catalog 只公开 name/description/version/scope/
package digest/resource count；完整 `SKILL.md` body 只在用户选择或模型调用 `load_skill` 后进入当前因果视图。
默认 roots 的优先级从高到低为：

```text
<workspace>/.longo/skills
<workspace>/.agents/skills
~/.longo/skills
~/.agents/skills
```

发现只扫描 root 的直接子目录并有 512 entries/root 硬上限；invalid package 不会被悄悄忽略，而使 catalog
coverage 变为 `PARTIAL` 并附 `INVALID_PACKAGE`。同名 Skill 采用 project-over-user precedence。协议搜索最多
返回 100 项，reference identity 绑定 name、包摘要和 scope；提交时 Java 重新发现并复核 identity，
因此 Browser label、digest 或已过期候选都不能成为 authority。

显式选择后，Product Host 在 workspace 外、owner-private `skill-context/<workspace-digest>/snapshots` 中以
atomic write、fsync、JVM/OS lock 保存 instruction-only snapshot；snapshot 再绑定 instruction SHA-256 与
package digest，最多 256 份。这样即使源 Skill 被修改或删除，已提交 USER prompt 的 instruction body仍可在
Session Resume 时稳定重建；supporting resources 不复制，源 package 漂移后读取会确定失败并要求用户重新选择，
不会把旧 instruction 与新 script/reference 混用。每个 prompt 最多显式激活 8 个 Skill，instruction aggregate
最多 2 MiB；普通后续 prompt 不会无提示继承上一次显式选择。

模型看到 catalog metadata 后可调用 `load_skill(name, packageDigest)`；成功 ToolResult 携带 causal binding，
随后才出现 `read_skill_resource`。resource 必须是当前 active package 内、非 `SKILL.md` 的普通 UTF-8 文件，
不跟随符号链接，单次最多 64 KiB，并在完整包摘要与文件身份读前/读后复核后返回。`scripts/` 只是
可读取资源；任何真实执行仍必须走普通 Tool、Effect、Governance 与 Approval 边界。官方格式的
[client integration guide](https://agentskills.io/client-implementation/adding-skills-support) 与
[specification](https://agentskills.io/specification) 只作为兼容规范，Longo 负责自身 Skill 集成中的激活、快照绑定与权限检查。

如果四个 roots 都没有有效 Skill，Product Host 不向 Harness 注册 Skill contributor/tool provider，最小同模型
基线不发生任何变化。安装 project/user Skill 本身是显式 opt-in；在真实 held-out 同模型任务胜过最小基线前，
产品不得内置默认 Skill pack、自动选 Skill 或把它提升为默认 Harness capability。

headless/CI 示例：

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

终端会从自身旁边解析 `runtime/bin/longo-app-server`，用户运行产品包时不需要另装 Java、Node 或 Bun。源码开发时仍可用 `--runtime-command` 传入一个精确可执行路径；它不会经过 shell。

## 3. 构建与验证

构建要求 Maven、Bun 1.3.14 和 `unzip`；`local` 分发门禁要求实际选中的 JDK 17，`managed` 要求 JDK 21 或以上，均由 `scripts/product-execution-mode.ts` 校验。输出目录必须不存在：

```bash
sh scripts/build-terminal-product-distribution.sh /tmp/longo-code
sh scripts/verify-terminal-product-distribution.sh
# Optionally promote only after all checks pass, under an existing parent directory:
sh scripts/verify-terminal-product-distribution.sh /absolute/new/longo-code
# Archive the promoted, digest-complete directory without overwriting; verify after extraction:
sh scripts/package-terminal-product-release.sh \
  /absolute/new/longo-code /absolute/new/longo-code-darwin-arm64.tar.gz
```

当前命令、输入和阈值以 `scripts/verify-terminal-product-distribution.sh` 为准。

| 验证范围 | 所需事实 |
|---|---|
| 制品完整性 | 精确文件集合、checksum、SBOM、launcher manifest、必需 Provider factories，以及不依赖用户 Java/Node/Bun 的 bundled Runtime |
| 配置与凭据 | 配置目录/文件为 0700/0600，无凭据形状字段；拒绝 symlink、错误归属和权限；凭据不进入 argv、日志、Session 或普通配置 |
| 客户端与 JVM | 所选 Maven 产品图、TypeScript/Terminal 类型和单测，以及实际 JVM 跨语言门禁；编译成功不能替代进程通信与关闭 |
| 离线诊断 | `longo doctor --json` 用夹具凭据完成 initialize、`session/list`、shutdown；缺凭据显示 attention，不读取真实用户 Keychain、不发模型请求 |
| 任务闭环 | 真实 Product Host、独立工作区、审批、read/patch/command、独立项目验证，以及 ANSWERED 与已验证交付的区分 |
| 会话恢复 | 跨进程 list/选择/历史展示、恢复已保存的当前模型档案、从已提交回合分叉；不完整执行只经显式 recovery 继续 |
| 权限与不确定性 | PROJECT 与 SESSION grant 生命周期、撤销、重复操作、Host crash、原工作区占用及无盲重放的 UNKNOWN |
| 终端体验 | 多轮、精确多行输入、bracketed paste、控制字符与长度边界、可消歧 ID、分页 artifact 完整性；tmux/IME/clipboard 另做平台检查 |
| 资源预算 | 多次新进程的首帧、初始化、Terminal/JVM RSS 和 CPU；idle CPU 使用每轮 10 秒窗口并保留联合 p50 <1% 门槛 |

验证脚本在所有必需检查通过并保存完整报告后，才将候选目录移到指定位置。

## 4. 实现边界与发布限制

### 会话与模型档案

Product catalog 的 metadata 和 transcript 位于同一 owner-private package，ID 绑定 canonical workspace。
新 package 在独立 staging 中完整构建后发布；分叉不改写源 transcript。
同源、同目标和同选择意图的显式重试保持幂等；不同谱系或模式重用 target、损坏条目、符号链接、
非 owner-only 目录和扫描越界均拒绝。

会话记录创建来源。`ROOT` 表示新建，`INHERIT` 表示分叉时继承源档案，`CURRENT` 表示分叉时选择 Host 当前档案。历史分叉须指定已有的回合边界，该回合以不含 ToolCall 的最终 ASSISTANT 消息结束。凭据、endpoint、超时和执行机器配置由当前进程提供。

上下文投影在 provider/protocol/model 匹配时保留原私有 continuation；不匹配时使用该 adapter
定义的中性投影，不修改原消息或持久日志。展示分页只输出 USER 和最终 ASSISTANT，
不导出 system/context、ToolCall/Tool result、Provider continuation 或内部 metadata/run identity。
分页受 32 KiB UTF-8 item、256 KiB page 和 512-item 上限约束，并清理控制字符。

CLI 可复制 ID 最多 160 字符，限制为字母、数字及 `_ . : / -`；App Protocol 仍保留 opaque ID，
其他客户端不受该 CLI 展示约束影响。

### 容器与验证结果

可选 command-container 配置选择 OCI 后端。它要求固定 image digest、显式 runtime/platform、
工作区绑定及 host-only 控制；Provider 凭据不转发。清理无法确认时不报告成功结算。
`LONGO_COMMAND_CONTAINER_WORKSPACE_PATH` 仅接受 `/workspace` 或 `/testbed`，
并要求其余 container 配置同时存在。普通交互式产品不要求 VM 或容器，也不会创建或管理 VM。

synthetic executable、受控 Provider SSE、真实容器和真实在线模型分别证明不同边界。
只有原任务的独立 verifier、当前 changed-path 合同和 Runtime settlement 一致时才能报告任务成功；
`ANSWERED`、补丁生成、进程 exit 0 或单个容器 probe 都不能代替已验证代码交付。
token/cost 及字段完整性来自实际 Runtime 事实，缺数保留未知，不能伪装为零。

Provider 接入与故障验证遵循 [Provider 一致性契约](PROVIDER_CONFORMANCE.zh.md)，
模型质量方法见 [HarnessBench](HARNESSBENCH.zh.md)。

### 正式发布前仍需完成

- 对声明支持的 Provider，用专用、可轮换凭据完成在线请求和冻结真实任务集验证；
- Docker、native Linux rootless/rootful、cgroup/SELinux、跨平台 OCI conformance，
  以及 Host crash 后按 label 发现并回收残留容器；
- 至少 3 个真实 JVM 仓库、30 个任务，以及 minimal/full 的同模型配对比较；
- 同一候选的 macOS/Linux/Windows 安装、升级、卸载、签名/公证及可复现制品；
- tmux、IME、clipboard、resize 平台矩阵；
- 24 小时进程 soak、恶意仓库评估、独立安全复核及第二个产品消费者。

当前 committed-boundary 显式分支恢复不等于任意 Provider/审批/Tool 中间态自动续跑，
也不提供外部效果的通用自动 reconcile。上述更强能力若成为承诺，须另有实现和故障证据。
