# Longo 第一方终端

[English](README.md) | 简体中文

这是 Longo Code 的 Developer Preview 终端客户端。OpenTUI React 只负责渲染，通过 `@ohyusu/longo-app-client` 消费版本化 App Protocol；Java 独占 Agent/runtime 验证与写入权威。

交互终端当前支持本地 Run 入口。Managed 或 ephemeral 原 Session authority 使用相同部署配置执行 `longo --web`。终端在进入 READY 前检查 runtime authority，对不支持的组合拒绝，不提交 Run，也不改变执行模式。

当前产品能力：

- 有界 session/run/event 投影，无第二套 Agent 状态机；
- 清楚标为非最终内容的流式 Markdown；
- 客户端验证终态 chunk 后才展示完整性已核验的权威最终输出；
- 每次已验证结果之后支持同进程连续任务输入；每个任务获得新的 Java Runner/Workspace/Provider 资源；渲染 transcript 有界，持久 Session 历史仍由 Java 管理且可重放；
- Tool/event 时间线和 Runtime 终态；
- READY 前使用 Java Coding outcome 与一个 snapshot-stable `workspace/diff` page 填充 Runtime 交付证据卡。交叉检查 status/count/truncation/path ordering，渲染返回的每个 SHA-256/deletion 事实，暴露 verification relation/admission、scope/evidence completeness、execution isolation 和保留 artifact。模型 final 永不替代这些产品事实；
- `/artifact N` 只打开交付卡公告的 stdout/stderr artifact。每次获取一个经 digest/size/offset 核验的 App Protocol page，缓存已查看页，保留跨 range 的 UTF-8 切分，转义终端控制字符，对 binary output 使用精确 offset hex view；不读取任意 path 或重跑命令；
- 精确调用审批 modal，不能批准被截断的参数；
- capability-gated Enter steering 与 Alt/Option+Enter follow-up，明确区分已接纳 intent 和权威 Runtime 消费；
- 初始 task、steering、follow-up 及 recovery draft 共用有界多行 composer。Enter 提交，Shift+Enter/Ctrl+J 插入换行；bracketed text paste 在 tmux-control recovery、ANSI/control 移除、CRLF/NFC 规范化及 selection-aware 262,144 字符 App Protocol 上限后保留行结构。显式 binary 和非法 UTF-8 paste 插入前拒绝；用户首尾空白贯穿 controller 和 TypeScript wire boundary 保留；只有完整单行才能执行 slash command；
- READY 终端 composer 中，`/implement <task>` 请求该 Turn 修改工作区。Host 未观察到文件改变时，交付卡在模型回答旁显示此事实。已记录的 verification attempt 展示其 command、outcome 及观察到的 exit code。后续普通 prompt 可请求解释。两者均受现有审批规则约束；
- 默认持久 Session identity、显式 ID 跨进程 resume、`--continue`、启动时 `--resume` 及可搜索的 `/resume` 项目 Session picker；Session 事实和选择来自 Java Host，而非终端自有 breadcrumb；
- 多页项目 Session 中 PgDn 加载下一较旧页，PgUp 返回较新页。输入文字按词筛选当前页。在支持 searchable task catalog 的 Host 上，`/resume <phrase>` 也搜索本页以外匹配。编辑 filter 后用 Ctrl+F 按 title、精确或部分 ID、provider、model 或 reasoning effort 搜索。Host 在应用结果上限前搜索精确当前 workspace；旧 Host 跨 workspace 搜索，picker 在本地过滤。如果任一搜索达到上限，picker 报告数量和范围并提示收窄搜索；
- 由独立 Java `session/lineage` capability 支撑的 `/branches [query]` family picker；每个可见 child 有可见 parent，512 条结果有界时保留当前 ancestry，搜索保留匹配 ancestry，读取缺失不创建状态；
- recent/family picker 行始终显示精确协议 Session ID 的头尾形式；紧凑显示冲突时回退完整 ID。选中 footer 包含精确 ID、profile、recency、message count 和 parent version，展示受终端宽度约束。不换行行防止长 title 覆盖 picker 界面。大小写/空白规范化的 AND-word 搜索涵盖 title、完整 ID、Provider/model、reasoning mode、completion 和 parent identity，选择仍传递原 Host-validated object；
- 启动或选择 Session 后自动安全恢复展示：Java 投影一个不可变 snapshot，含 USER/ASSISTANT 文本及受限 Tool status metadata。Terminal 将恢复文本标为 `COMMITTED`（包括伴随 Tool call 的 assistant 文本），当前 digest 已核验的 output 仍单独标为 `FINAL RESPONSE`。system/context 消息、私有 continuation、原始 Tool output 永不进入 renderer；
- `COMPLETED/INCOMPLETE` committed-tail 事实独立于 Coding task 成功。Incomplete Session 在 Terminal 和 Java Host 均不能接受普通 prompt；`/recover` 或 `/recover --current-model-profile` 调用专用 `session/recover`，原子地将其保留于 Host 签发的最新 tip recovery branch，并将固定 workspace reconciliation draft 放入 editor，不提交。用户必须确认 draft，未记录 effect 保持 unknown；缺失结果永不作为重复 write 的权限。确认 start 携带 `RECOVERY`；其首个新 USER commit 消耗该 branch，因此再次中断需要再次 `/recover`，而非盲目 retry；
- READY 状态 `/fork` 保留 source 的不可变 model profile；显式 `/fork --current-model-profile` 原子创建使用 Host 当前 provider/model/reasoning/output 设置的新 branch；source 不变，完成消息显示实际绑定 profile；
- 精确 argv 进程监管、stderr 排空、有序关闭及强制防孤儿进程；
- renderer 加载前首次 provider/model setup，使用仅 owner 可访问、严格、原子替换且从不包含凭据的配置文件；
- macOS Keychain login/status/logout 使用精确无 shell argv；环境 credential 仍为显式自动化 override，仅选中 credential 进入 Runtime 子进程；
- headless renderer 测试和独立 Bun executable 生成。

开发运行以精确 argv vector 注入 Java 命令。组装产品将 `runtime/bin/longo-app-server` 放在独立 terminal 旁，因此安装后的 terminal 不查找用户 JDK、Node 或 Bun。已安装 Provider 来自该产品的 manifest 与 factory 集合；Terminal 和 Host 拒绝缺失 pack。源码存在不证明旧 bundle 包含相同 Provider 或 API。

此 package 仍为 private，无 npm 安装入口。使用下方命令构建和验证源码 distribution。本地 bundle、未签名构建或 offline smoke 不建立已签名/notarized 公开发布资格。

普通交互使用不需要 VM 或 container。外部 OCI engine 是用于无人值守隔离/评估的可选 Product Host command boundary；terminal 不安装、创建或管理 VM。

组装产品后，首次交互式 `longo code` 打开与 `longo configure` 相同的 setup 流程。当前 DeepSeek pack 提供 `deepseek-flash`（DeepSeek V4.1 Flash）、保留的 `deepseek-v4-flash` 和 `deepseek-v4-pro`。已安装 catalog 和保存配置决定实际默认值，用 `longo config show` 检查。其他 Provider 要求其实际 pack 及该 pack 接受的 model。Java configuration owner 将偏好保存在 `<configuration-directory>/config.json`，目录 mode 0700、文件 mode 0600。未知字段、symlink、不安全权限、不完整环境选择及过大值 fail closed。API key 经操作系统 prompt 输入，不接受 CLI 参数或 config field。

显式绝对 `LONGO_CONFIG_DIRECTORY` 优先。否则用 `$XDG_CONFIG_HOME/longo`，XDG 未设置时用 `~/.config/longo`。macOS Keychain service 使用 `longo-${provider}`。terminal 使用 Java configuration owner，而非单独偏好 store。

```bash
longo code                    # first launch configures, authenticates, then opens the product
longo configure               # rerun the interactive provider/model wizard
longo config show             # shows preferences, never a credential
longo auth login deepseek     # macOS Keychain prompt; secret is not present in argv
longo auth status deepseek
longo auth logout deepseek
longo --continue              # newest session in the canonical project
longo --resume                # searchable startup picker
# In the ready multiline composer: Enter submits, Shift+Enter/Ctrl+J inserts a line;
# submit the next task, /new, /resume [query], /branches [query],
# /history, /fork [--at N] [--current-model-profile], /recover [--current-model-profile],
# /artifact N, or /exit
```

CI 与 secret-manager 集成也可提供 provider/model pair 和匹配 API-key 环境变量。环境选择是原子的，优先于偏好；半指定 provider/model pair 被拒绝。当前 native credential-store 支持仅为 macOS Keychain，因此非 macOS 开发 package 必须使用对应 API-key 环境变量，直到其已签名平台 package 添加 OS-native store。

对于 `openai-compatible`，先配置 gateway，或为该 provider 执行 `longo auth` 时提供 `LONGO_BASE_URL`。每个 gateway URL（包含 path）都有自己的 Keychain entry。自动化启动将 `OPENAI_COMPATIBLE_API_KEY` 与同一 `LONGO_BASE_URL` 配对。较旧 provider-only entry 保留于 Keychain；针对所需 gateway 运行一次 `longo auth login openai-compatible` 绑定 credential。其他 provider 的显式 `LONGO_BASE_URL` override 要求在环境中提供匹配 API key。默认 Keychain entry 保留给标准 provider 配置。

从仓库根目录，使用固定 Bun 版本及所选 Java assembly 要求的 JDK，运行源码客户端与进程边界门禁：

```bash
sh scripts/verify-first-party-terminal.sh
```

真实跨语言 gate 启动生产 `LongoAppServerMain`，由其发现确定性 test-only `CodeProductHost` service。首个 Java model turn 活跃时发送 steering 和 follow-up，再通过后续 Runtime turn 及已验证终态输出证明两者均被消费。不用 fixture main 绕过生产 launcher，也不从 ACK 推断消费。第二个 gate 启动并关闭两个独立 Java App Server 进程。第二个进程从无关 ID 开始，通过 `session/list` 发现最新项目 Session 并选择；只有 `session/transcript` 在新 task 前展示首进程精确已提交 USER/ASSISTANT pair 时才通过，随后模型必须在新 USER 消息前接收该 pair。第三个 gate 保持一个真实 Java 进程存活并执行两个连续 task，仅当第二个新 task 接收第一个 task 已提交 Session history，且 terminal 返回 `READY` 而不丢失已验证 transcript 时通过。第四个 gate 执行真实 Java patch、精确 approval 和 `javac` 验证，再经相同 controller 和 App Protocol viewer 路径打开 Runtime 公告的一个 command artifact。

默认 Local Terminal distribution 使用 Bun 1.3.14、JDK 17 及配对 CompileFlow Maven artifacts。Managed bundle 使用 JDK 21 或以上。两个构建均选择产品 Maven profile。若 Maven 使用隔离 repository，将 `LONGO_SMOKE_MAVEN_REPOSITORY` 设为相同绝对目录，使 packaged smoke 的 offline workspace 命令能解析构建依赖。

从仓库根目录运行生产 distribution gate：

```bash
scripts/verify-terminal-product-distribution.sh
# Optional: promote only after every gate passes; the parent must exist and output must not.
scripts/verify-terminal-product-distribution.sh /absolute/new/longo-code
```

晋级 gate 在构建全新独立 terminal、jlink runtime 和 checksum 固定依赖闭包前，运行选定 Java reactor、TypeScript 和 Terminal 检查及真实 JVM 跨语言 case。验证当前 manifest 必需 factory、配置权限、凭据不持久化、standalone help、packaged initialization 及有界 resource trial。精确模块、case 和阈值由 executable gate 定义，不由本指南历史计数定义。

packaged smoke 使用可丢弃 workspace 和 loopback Provider fixture，验证原 Session 发现、已提交历史、审批、tool、经验证的修改、显式 branch recovery，以及不确定 Provider dispatch 后不自动 replay。也检查安装后无需系统 Java、Node 或 Bun 即可执行。fixture 不发送 live Provider 请求。

发布工程仍需针对实际候选完成所声明平台、签名/notarization、交互输入和安装/升级矩阵。确定性 test-service distribution 仍可通过 `scripts/verify-terminal-distribution.sh` 验证其更窄的协议 fixture 范围。

`skipLibCheck` 仅限 renderer，因为 OpenTUI 0.5.1 已发布的 `InternalKeyHandler.emit` 声明在 TypeScript 7 下与较新 Node `EventEmitter.emit` 声明冲突。protocol client package 保留完整声明检查。
