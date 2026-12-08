# Longo 终端客户端

[English](README.md) | 简体中文

Longo Code 终端目前为开发者预览版，使用 OpenTUI React 展示界面，通过共享 TypeScript App Protocol 客户端连接 Java。操作校验、Agent 执行及工作区写入由 Java 负责，终端不维护另一套运行时。

交互终端支持 Local Run 入口。对于 Managed 或临时原 Session 服务，使用相同部署配置下的 `longo --web`。终端在 READY 前检查服务类型，不支持时不会提交 Run 或擅自切换模式。

## 启动会话与配置模型

按[验证与构建分发物](#验证与构建分发物)构建本地分发物。将生成的 分发目录加入 PATH，或直接运行其中的 longo 可执行文件。此私有包没有 npm 安装入口。组装后的产品在独立终端旁提供 runtime/bin/longo-app-server，因此安装版不需要系统 Java、Node 或 Bun。开发启动使用明确 argv，不经过 shell。

首次运行进入与 `longo configure` 相同的设置流程。已安装 DeepSeek 包提供 deepseek-flash（DeepSeek V4.1 Flash）、deepseek-v4-flash 及 deepseek-v4-pro，实际默认值由模型目录和已保存配置决定。其他模型服务需要安装对应模型包，且模型必须受支持；终端和 Host 都会拒绝缺失的模型包。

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

Java 在配置目录下的 config.json 保存偏好，目录权限 0700、文件权限 0600。绝对路径 LONGO_CONFIG_DIRECTORY 优先，否则使用 XDG_CONFIG_HOME/longo 或 ~/.config/longo。未知字段、符号链接、不安全权限、过大值及不完整环境配置均被拒绝。密钥不通过命令行参数或配置字段传入。

macOS 使用 Keychain，服务名为 longo-${provider}，login/status/logout 使用无 shell 的明确参数。CI 或非 macOS 开发可同时提供完整模型服务/模型组合及对应 API-key 环境变量，环境配置整体优先于保存偏好，不接受半配置。只有所选凭据进入 Java 子进程。终端原生凭据存储目前仅支持 macOS Keychain。

OpenAI 兼容网关需先配置完整 URL（含路径），或在 auth 命令中提供 LONGO_BASE_URL。每个网关有独立 Keychain 条目；自动化运行使用匹配的 OPENAI_COMPATIBLE_API_KEY 和 LONGO_BASE_URL。旧 provider-only 条目保留，针对目标网关执行一次 `longo auth login openai-compatible` 即可绑定新条目。覆盖其他模型服务默认 URL 时，需要同时提供匹配的环境密钥。普通交互无需 VM 或容器；无人值守隔离和评测可以使用已有 OCI 引擎，终端不安装或管理虚拟机。

## 执行任务

初始任务、运行中补充指令、后续任务及恢复草稿使用同一个多行编辑框。Enter 提交，Shift+Enter 或 Ctrl+J 换行。宿主支持时，Alt/Option+Enter 提交后续任务。补充指令及后续任务收到确认，仅表示请求受理，不代表模型循环已经使用它。如果在等待确认时继续编辑，确认到达后不会清空已经修改的文字。

粘贴在处理 tmux 控制序列、移除 ANSI/控制字符及 CRLF/NFC 规范化后保留行结构和用户首尾空白；扣除将被替换的选中文本后，输入上限为 262,144 个 UTF-16 代码单元。明确二进制及非法 UTF-8 不插入。斜线命令必须是完整单行。

使用 `/implement <task>` 请求修改工作区。如果 Java 未观察到文件变化，交付卡会在模型回答旁明确显示。下一条普通消息可以要求解释。审批展示确切参数，截断的调用不能获批。

流式 Markdown 是临时内容。终端校验最终分片后展示正式输出，并保留有上限的对话、工具时间线及运行终态。同一进程内多个任务各自使用新的 Java Runner、Workspace 和 Provider 资源；会话历史由 Java 管理。

进入 READY 前，交付卡结合 Java Coding outcome 和一个固定读取位置的 workspace/diff 页，检查状态、数量、截断、路径顺序，并显示返回的 SHA-256、删除记录、验证关系及接纳、范围与证据完整性、隔离方式和保留制品。模型回答不能代替实际修改或检查结果。已记录的检查显示命令、结果及观察到的退出码。

`/artifact N` 只打开交付卡列出的 stdout/stderr 制品。每次读取检查摘要、大小及偏移，缓存已查看页，正确处理跨页 UTF-8，转义控制字符；二进制使用带准确偏移的十六进制显示。不读取任意路径或重新执行命令。

## 继续、分支与恢复

持久 Session ID 及选择由 Host 管理。--continue 选择项目最近会话，--resume 打开启动选择器，READY 时也可用 /resume。PgDn/PgUp 查看更早或更新页，输入文字筛选当前页；Host 支持搜索目录时，/resume phrase 可搜索页外结果。Ctrl+F 搜索标题、完整或部分 ID、模型服务/模型和推理强度。当前 Host 在限制结果数前按准确工作区搜索，旧 Host 返回跨工作区结果后由终端筛选。达到上限时显示数量和范围，提示缩小搜索。

/branches 使用 session/lineage。512 条结果上限内保留当前祖先，搜索保留匹配祖先，每个可见子节点都有可见父节点；读取缺失不创建记录。最近及分支列表显示确切 ID 的首尾，冲突时显示完整 ID；底部展示完整 ID、模型配置、最近时间、消息数及父版本。限制行宽并禁止换行，避免长标题遮挡界面。

Java 投影固定会话记录，仅包含 USER/ASSISTANT 文本及受限工具状态，不包含系统或上下文消息、私有续接及原始工具输出。恢复文本标为 COMMITTED，包括工具轮伴随的助手文本；只有当前经摘要验证的输出标为 FINAL RESPONSE。

Host 根据每个已提交的 Session 版本判断如何续接。会话中断后，使用 `/recover` 将原有记录保存在新的恢复分支中。如需在该分支中使用当前模型配置，可用 `/recover --current-model-profile`。恢复分支保留原会话的可见标题。请先检查恢复草稿再提交；准备恢复分支期间输入的指令会保留。重复写入前，先核实上次操作对工作区的影响。用 `--session-id` 或 `/resume` 重新打开尚未使用的恢复分支时，可以直接提交恢复指令，也可以用 `/recover` 在该分支载入建议草稿。首条新提交的 USER 消息会消耗本次恢复资格。再次中断时需要新建恢复分支。

在同一 Session 版本上，`/history` 刷新会保留已准备的 `/verify` 提交方式。如果其他轮次已推进会话版本，请先检查新记录，再准备验证。

READY 状态下 /fork 保留原模型配置。历史切点必须止于已接纳的最终助手响应，才是完成的续接位置；被最终结果检查丢弃的候选响应不是已完成的回答。/fork --current-model-profile 显式使用当前模型服务、模型、推理及输出设置创建分支。原会话不变，完成消息显示实际绑定的模型配置。终端会读取新分支的真实历史，而不是沿用原会话的缓存。如果创建成功后读取失败，在新分支中执行 `/history` 重试即可，无需再创建一个分支。

## 验证与构建分发物

在仓库根目录使用固定 Bun 版本及对应 Java 装配要求的 JDK：

```bash
sh scripts/verify-first-party-terminal.sh
```

跨语言测试启动正式 LongoAppServerMain，使用确定性的测试 CodeProductHost。它验证真实 Java 模型轮中受理的补充指令及后续任务确实在后继轮被使用，不能仅看 ACK。独立场景在新 JVM 中打开原 Session，下一次模型调用前核对已提交 USER/ASSISTANT 历史；另一场景在同一 JVM 连续执行两个任务。还验证 Java 修改、确切审批、javac 检查及保留制品读取。

默认 Local 分发物需要 Bun 1.3.14、JDK 17 及[配套 CompileFlow 制品](../../../integrations/compileflow/README.zh.md)，Managed 需要 JDK 21+。两者均使用产品 Maven profile。如果 Maven 使用独立仓库，将 LONGO_SMOKE_MAVEN_REPOSITORY 指向同一绝对目录，确保打包后的工作区检查可解析离线依赖。

```bash
scripts/verify-terminal-product-distribution.sh
# Optional: promote only after every gate passes; the parent must exist and output must not.
scripts/verify-terminal-product-distribution.sh /absolute/new/longo-code
```

分发验证执行选定 Java、TypeScript、终端及实际跨语言用例，再构建独立可执行文件、jlink 运行时及带校验和的依赖集合。检查所需模型工厂、配置权限、凭据不持久化、帮助、初始化及资源限制。打包冒烟使用独立工作区和本地测试模型服务，覆盖历史、审批、已验证修改、分支恢复及未知调用不自动重发，还检查无系统 Java、Node、Bun 时的运行。不需要真实模型请求。

较窄的 `scripts/verify-terminal-distribution.sh` 验证确定性协议测试服务。公开发布仍须验证实际平台、交互输入、安装升级和适用签名；本地未签名包不能代替正式安装包资格。

仅界面模块使用 skipLibCheck，以绕过 OpenTUI 0.5.1 的 InternalKeyHandler.emit 与 TypeScript 7 下新版 Node EventEmitter.emit 声明冲突。共享协议客户端保持完整声明检查。
