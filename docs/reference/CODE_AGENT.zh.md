# Longo Code：本地编码工具与执行

[English](CODE_AGENT.md) | 简体中文

> 开发者预览 · `longo-code`

默认 JSON 模式提供八个工具，LARK patch 模式提供六个。两种模式使用同一个运行时，命令隔离方式由宿主选择。

## 1. 定位

Longo Code 在 Longo 运行时上提供编码工具。工作区、Git、shell、Maven 和 Gradle 的具体操作独立于 Core。应用可以读取项目、校验并应用补丁、执行检查，再报告实际发生的修改。本地实现通过测试不等于真实任务效果或跨平台隔离已经得到验证。

一次编码任务的执行过程如下：

```text
Capture a deterministic project baseline
  → Discover files; read/search content and SHA-256
  → Validate the complete patch before writing
  → Run bounded verification commands
  → CodeAgentService reports changes, verification, command occurrences and artifacts
```

核心公共入口包括：

- `CodeWorkspace`：拥有工具、路径策略、命令证据和生命周期；
- `CodeAgent`：把任意 tool-capable `AgentModel` 与 workspace 组合为普通 `Agent`。
- `CodeAgentService`：一个 workspace/evidence scope 只运行一个逻辑 Coding task；
- `CodeRunOutcome`：保留原始 `AgentResult`，另给出产品级 `COMPLETED / ANSWERED / PARTIAL / UNKNOWN / FAILED`
  以及 change、verification、execution occurrence、artifact 证据。

这些组件复用原运行时的事件和审批规则，不依赖具体模型服务。

## 2. 最小集成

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

这是最小只读装配：Harness 负责把两个 workspace Context snapshot 冻结进每个 exact Step，
workspace 的只读 authority 在 handler dispatch 前再次拒绝 patch/command。需要修复任务时使用显式
workspace-write authority，并由 Host 在唯一 exact Tool admission gate 组合 argv/cwd policy、
交互 approval 与部署授权；需要封闭 command world 时显式选择固定 OCI runner。Patch 和 command 的 Kernel 声明只有
`EffectKind.WRITE`，这不会赋予幂等、自动 retry、reconcile、approval 或“安全重放”语义。

`repositoryInstructionsContextSource()` 是 workspace 打开时捕获的任务级不可变快照，不是新的 System
Prompt。它确定性发现 root 和 nested `AGENTS.md`，把 root 作用域定义为整个项目、nested 作用域定义为其
目录子树，重叠时 deeper precedence 更高；每一项都标记为 `UNTRUSTED / HOST_PRIVATE / EPHEMERAL`，只进入
Provider 视图，不进入 Session 或 Runtime result。遍历固定最多 32 层/100,000 entries，内容最多 128 个
文件、64 KiB/文件、256 KiB aggregate；符号链接、非法 UTF-8、不可见控制字符、文件读取期间身份变化及任何
上限都会产生显式 incomplete manifest，不会静默声称完整。仓库内容只能约束项目惯例和验证预期，不能授权
密钥、越出 workspace、发布、破坏操作、绕过 exact Tool admission 或削弱 Host policy。

修复任务应通过 headless 产品边界消费结果：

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

`CodeAgentService` 不拥有 runner/workspace，也不复用累计 evidence 执行第二个任务。产品级
`COMPLETED` 要求任务打开基线与当前 product tree 之间存在真实差异、证据完整有界，并且绑定当前
tree 的已识别验证命令覆盖全部变更路径。变更集不依赖 Tool 来源：命令创建/修改/删除会被纳入，
已回滚到基线的瞬时修改不会冒充成果。Runtime 正常完成且完整树证据证明没有 task-scoped change 时为
`ANSWERED/code.answered`：它只证明最终回答闭合且没有代码交付，不认证回答内容，也不把修复请求冒充成已交付。
无变更证据不完整或变更验证缺失、过期、范围不足为 `PARTIAL`，任一 operation/recovery 不确定性为 `UNKNOWN`。
System instruction 因而允许解释、review 与“无需改动”结论，但任何实现/修复/修改声明仍必须有 observed diff
与当前 command evidence；不增加 intent classifier。

Maven 命令可以按 JUnit 标签、测试引擎、类名或文件清单只运行一部分用例。Longo 会保留实际退出码。显式使用 Surefire 或 Failsafe 选择器时，成功记录为局部检查，例如 `mvn -Dgroups=smoke test`。开启 `maven.test.skip.exec` 只产生编译级证据。需要用 Maven 验收整个模块时，在同一版本的源码上运行覆盖该模块的无筛选测试，并核对实际用例结果。

Failsafe 可将集成测试的失败延后到 `verify` 阶段处理。如果 Maven 进程退出 0，但当次输出与选定模块刚写出的标准 Failsafe 报告都显示相同失败，Longo 会把这次验证记录为失败，并保留原始退出码。后续修复并通过检查时，两次执行各有记录。

CLI 继续复用 `longo-cli` 的 `AgentApplication` 组合面，不引入 Code 专用 Provider
配置系统。`run --events` 在 stderr 输出完整 `AgentEvent` NDJSON；最终文本在 stdout，便于人和
自动化同时消费。

## 3. 工具规范语义

默认 `CodeEditingProtocol.COMPATIBLE_JSON` 暴露 `read_file`、`read_files`、`list_files`、
`search_files`、`edit_file`、`write_file`、`apply_patch`、`run_command` 八个工具。
显式选择 `LARK_APPLY_PATCH` 时保留四个读取工具和 `run_command`，以一个 freeform `apply_patch`
承担编辑，共六个工具。两种模式复用同一工作区权限边界、日志和运行时，不增加另一条执行路径。本地 Product Host 仅在确切模型能力配置同时声明自由文本和 Lark 语法工具支持时选择 `LARK_APPLY_PATCH`。其余配置（包括能力未知的配置）使用 `COMPATIBLE_JSON`。嵌入式应用可以显式选择自己支持的协议。

### 3.1 `read_file`

- 只接受相对于工作区的路径；拒绝绝对路径、`..`、`.git`、保留临时路径和符号链接；
- 只读 regular UTF-8 text，拒绝 NUL、非法 UTF-8 和大于 4 MiB 的文件；
- 单次可见内容不超过 256 KiB，可按起始行、最大行数和字节数取窗口；
- 行窗口逐字符定位，原样保留 CRLF、CR、LF、NEL、LS、PS 及混合换行，返回内容可直接作为
  `apply_patch.oldText`，不会因读取而归一化文件；
- 始终返回完整文件 SHA-256、encoding、`lineEnding`、`mixedLineEndings`、
  `endsWithLineEnding`、总行数和截断事实；行尾事实针对完整文件，而不是当前窗口；
- SHA-256 可绑定后续 targeted update 的完整文件版本；是否必填取决于下述具体写入操作，不能代替
  完整内容是否仍在当前模型请求中可见的证明。

**`read_files` 批量读取**

- 接受有界的独立读取请求，结果保持输入顺序；单项错误以该项的 `ok=false` 返回，不抹掉其他读取结果；
- 每项沿用 `read_file` 的路径、编码、窗口和文件上限；聚合输出另有总量边界；
- 明确报告 requested/returned/omitted 数量、`omittedPaths` 与截断 reasons。被聚合上限省略、
  或只返回部分内容的文件，不能作为完整文件替换的读取证明。

### 3.2 `list_files`

- 以 workspace 根或一个安全的现存子目录为起点，不调用 `find`、`ls` 或 shell；
- 返回相对于工作区的路径、`FILE/DIRECTORY` 和文件字节数，按字典序稳定遍历；
- 支持 glob、递归、`ALL/FILES/DIRECTORIES`、最大深度和最大结果数；`**/` 同时匹配根文件；
- 复用 canonical path、artifact、符号链接和固定 VCS/build/dependency noise 边界；每次调用另建立
  root/nested workspace `.gitignore` 快照，支持 last-match negation、anchored/basename/directory rule、
  bracket glob 与 segment-aware `**`；
- 最多 64 层、2,000 个结果、单目录保留 10,000 个按字典序最小的 entry、结构化输出 1 MiB，
  并受 Tool deadline/cancellation 约束；
- 返回 `COMPLETE/PARTIAL`、visited/ignored/unreadable 数量、timeout 和稳定截断 reasons；`ignore`
  子对象独立公开 `WORKSPACE_GITIGNORE_ONLY`、coverage、加载文件/规则数量、硬上限与失败原因；
  单目录、深度、结果或输出截断不会冒充完整发现；
- 它不返回内容或写前置 hash；修改前仍须通过 `read_file`/`search_files` 获取完整文件 SHA-256。

### 3.3 `search_files`

- 固定字符串是默认，regex 必须显式请求；query 不能跨行；
- 固定字符串用 Java `indexOf` 搜索，正则用 RE2/J 1.8。覆盖范围包括未命中、不可读和超过上限的候选文件；
- RE2/J 保证对输入长度的线性时间；不支持 backreference/look-around 等回溯特性的表达式会作为
  已知失败反馈，不会静默换回 Java regex；
- 固定忽略 `.git/.hg/.svn/.gradle/.idea/target/build/out/node_modules`、artifact、符号链接；另与
  `list_files` 共用 root/nested workspace `.gitignore` 语义；显式指定被规则忽略的根目录时关闭该子树规则
  并返回 `disabledForExplicitRoot=true`，使生成目录仍可诊断；
- 不读取 `.git/info/exclude`、用户 global excludes 或 Git index tracked state，保证相同 workspace bytes
  不受机器个性化配置影响；最多读取 128 个规则文件、64 KiB/文件、256 KiB aggregate、4,096 条规则，
  unsafe/非法 UTF-8/超限/竞态均 fail-open 但让 ignore 与语料 coverage 明确 `PARTIAL`；
  binary、非法 UTF-8、oversized 与 unreadable file 都计入部分覆盖；
- 候选集合固定为全局 workspace-relative 字典序最小的 10,000 个文件，不在文件系统遍历顺序上直接截断；
  单目录最多保留字典序最小的 10,000 项，遍历最多 64 层，任一上限都显式 `PARTIAL`；
- 单文件最多 4 MiB、返回 500 个 match、结构化 match payload 1 MiB；
- 每个结果返回 path、line、column、snippet 和当时完整文件的 SHA-256。长行的 snippet 从首个命中附近取最多 500 个 UTF-16 单元，省略号标记截去的一端或两端。匹配本身超过窗口时展示其开头，column 始终指向原行中的起始列。
- 同时返回 roots、engine、files considered/searched、ignored/skipped 分类、matches returned/omitted、
  所有 cap、timeout、coverage 与稳定截断 reason；`COMPLETE + 0 matches` 和
  `PARTIAL + 0 matches` 是不同事实；
- match/output cap 只截断投影，扫描仍继续计算当前已搜索语料中的 `matchesOmitted`；候选、文件、
  编码、I/O 或 deadline 缺口使 coverage 明确成为 `PARTIAL`。

### 3.4 `apply_patch`

默认 JSON 模式的输入是结构化文件列表，不接受 shell patch：

- 定点更新文件：`path + replacements[]`（`operation:"update"` 可省略）；`oldText` 必须精确且唯一，
  `expectedSha256` 可选，提供时再校验完整文件版本；
- 新文件：`path + expectedSha256:"absent" + content`（`operation:"create"` 可省略），父目录可缺失；
- 删除文件：`operation:"delete" + path + expectedSha256`；只需删除时允许最多 4 MiB 的 regular binary，
  仍必须由调用者提供精确摘要；
- 移动/重命名文件：`operation:"move" + path + destination + expectedSha256`，destination 必须 absent；
- 一次最多 16 个逻辑修改；move 在 journal 内展开为 destination create + source delete，file state 最多 32；
  一次最多创建 128 个父目录；每个 replacement 的 `oldText` 必须在原文件中唯一；
- replacement 互不重叠，无变化 patch 被拒绝；
- create/update/move 只接受 workspace 内 regular UTF-8 文件；delete 接受 workspace 内有 exact SHA-256
  前置条件的 regular text/binary；全部沿用单文件 4 MiB 硬边界。不需要也不允许用 `run_command` 代替
  结构化删除或重命名。

JSON 模式另提供两个单文件入口：`edit_file` 接受扁平的精确唯一 `oldText/newText`，完整文件 hash
同样可选；`write_file` 创建时要求 `expectedSha256="absent"`，替换现有文件时要求 exact SHA-256，
并且该版本的完整内容仍在当前模型请求中可见，来源只能是本 workspace 的完整读取或成功完整写入。
部分读取、搜索片段、被改写或投影的结果不能授权完整替换。这两个入口复用同一 patch 事务。

`LARK_APPLY_PATCH` 模式接收 `*** Begin Patch` / `*** End Patch` 包围的原始文本，支持 Add/Update/Delete
和可选 Move to；handler 独立解析并精确定位内容，再进入同一事务。它不同时暴露 JSON `edit_file/write_file`。

提交路径只有一条：

1. 解析所有请求；
2. 解析安全路径、读取最多 4 MiB 原始 bytes、验证 SHA-256；只有 create/update/move 再执行 UTF-8/text
   校验，delete 不解码内容；
3. 计算所有新内容；目标父目录缺失时在最近的现存真实祖先 staging，不提前创建目录；
4. 将原内容写为 `PATCH_BACKUP` artifact，并把 `absent/SHA-256` old/new state、staging path、old/new
   权限、缺失目录和步骤写入 1 MiB 有界的 patch journal（`schemaVersion=1`）；不支持的版本或无效记录按
   `JOURNAL_INVALID / UNKNOWN` 阻断后续写入，不执行恢复；journal 不可用时不开始写 workspace；
5. 写前再次验证全部前置条件；
6. 缺失目录 shallow-first 创建；每个目录必须先写入与 journal operation identity/digest 绑定的私有
   ownership marker 才成为 commit point。marker 不匹配的目录永不由恢复逻辑删除；
7. 每个 file state 在自身提交前再次验证前置条件；create/移动 destination 不使用
   `REPLACE_EXISTING`，外部并发出现会失败而不会被覆盖；move 先发布并验证 destination，再删除 source；
8. 每个 state 后记录 commit point，全部写完后重新读取并验证 absent/hash 与权限，再记录
   `COMPLETED` 并清理 marker；
9. 任一失败或取消逆序回滚已提交 state 和 owned empty directory；只有当前 new state 仍完全匹配时才
   恢复 old state，避免抹掉外部并发写。

工作区启动时按发布顺序和残留的暂存文件核对未完成的补丁日志。已确认完成的补丁无需重放，未修改的文件无需回滚。
只有能区分中断写入与外部独立修改时，才按逆序从已校验的备份恢复连续提交的部分。如果文件状态无法匹配、
父路径被换成符号链接、目录归属标记缺失或变化、目录非空、备份失效，或者权限与落盘证据不足，
系统会持久化 `UNKNOWN`，阻止后续补丁和命令，并保留外部内容。
move 保证 bounded UTF-8 bytes 与可用时 POSIX mode，不冒充 inode/xattr 保持或对外部观察者瞬时可见的
rename；整组 patch 仍不宣称跨文件系统或断电下的全局原子事务。
如果回滚不能证明，返回 outcome `UNKNOWN`，
绝不把不确定结果报告成“未写入”。成功结果也不使用 `atomic=true` 之类的模糊字段，
而是显式返回 `failureModel="rollback-or-unknown"` 与 `crashAtomic=false`。

### 3.5 `run_command`

- `argv` 和 `shell` 恰好选择一个；默认只允许 argv；shell 必须由宿主显式启用；
- cwd 必须是 workspace 内无符号链接的现存目录，不能是证据 artifact 目录；
- 子进程环境先清空；默认只继承 `JAVA_HOME`、`LANG`、`LC_ALL`、`PATH`；`HOME`、`TMPDIR`、
  `GRADLE_USER_HOME`、XDG config/cache 均指向 artifact boundary 内的 owner-private 临时目录，
  并固定 `TERM=dumb`、`NO_COLOR=1`。凭据变量默认不继承；宿主可显式扩充允许列表；
- 选择 `isolateCommandsInContainer(...)` 后，OCI workload 进一步固定为只继承 `LANG/LC_ALL`；
  Provider key、token、任意 caller 允许列表及宿主 `PATH/JAVA_HOME/HOME` 均不进入容器。env/cid
  控制文件放在永不挂载的 host-only 目录，命令无法伪造创建握手；
- model timeout 受 workspace 最大值与 Runtime deadline 双重约束；
- dispatch 前先取得工作区文件树 digest 并打开 stdout/stderr artifact；executable/cwd/permission 或
  evidence 准备失败保持 `FAILED_BEFORE_DISPATCH / KNOWN_FAILURE`；
- dispatch 后显式经历 capturing、进程退出、tree settlement、workspace capture 和 settled；
  reader、artifact、stdin、timeout、cancel、interrupt、存活后代或 workspace capture 任一证明不足都成为
  `UNKNOWN_AFTER_DISPATCH`，Runtime 不继续、不自动重放；
- timeout/cancel/interruption会终止所有已观察到的 ProcessHandle descendants，再记录是否仍有存活
  后代；settlement 分开报告 root exit、observed-tree settlement、`backendCleanupVerified` 与
  `cleanupProven`。Java Host runner 不拥有封闭 execution world，故即使当前已观察 tree 全部退出也始终
  报告 `backendCleanupVerified=false / cleanupProven=false`。Host command 可以发布只覆盖 root exit、
  捕获输出、当前可观察 tree 与 bounded 工作区快照的确定结果；它不声明 detached process 不存在，
  也不能作为 containment 证据；
- 每个 stream 的模型投影为 64 KiB head + 64 KiB tail、精确 omission marker 与截断 reason；
  完整捕获流以 SHA-256、size、created/expiry metadata 存入 opaque `artifact://<id>`；metadata 还绑定
  producer、Run/Turn/ToolCall、exact command digest 与执行前工作区摘要。单 artifact 最多保留
  16 MiB，超限也显式标为 `artifactTruncated`；
- 返回退出码、duration、command digest、分离 stdout/stderr、settlement history、前后 tree
  digest 和 exact occurrence 的 execution facts。模型和 Session 不看到 artifact 宿主路径或大日志全文；
- 非零退出在 root、捕获输出、当前可观察 tree 与 workspace snapshot 都 settle 时是可纠正
  `KNOWN_FAILURE`；执行记录明确标记所选的宿主进程、本地操作系统沙箱或 OCI 后端。
  参数/策略/启动失败是 dispatch 前的确定失败且不会被隐式重放。timeout 是 `UNKNOWN`；cooperative
  cancel 进入 Runtime cancellation终态，同时保留 UNKNOWN settlement evidence。

命令过滤器会拒绝直接执行 `git add`、`git commit`、`git push` 等 Git 发布相关命令。它只能防止误操作，不能隔离任意代码。脚本、编译器插件和子进程可以绕过命令名检查。请使用下文介绍的本地操作系统沙箱或 OCI 容器，并应用自己的审批策略。在无人值守运行前，验证实际引擎、平台和仓库风险。仅凭 Java `ProcessHandle` 无法证明已脱离进程组的子进程均已退出。

## 4. Workspace 与 evidence

`baselineJson()` 在工具执行前捕获：

- canonical root；
- 时间；
- Git repository/HEAD/最多 256 条 dirty path 与截断；
- Maven/Gradle marker、wrapper、多模块 hint、当前 Java feature 和最小 validation argv 建议。

项目探测只读取根目录小型 marker，不加载 Maven/Gradle、不执行插件，也不声称等价于 project
model。mixed/unknown 项目不提供猜测命令。

`evidenceJson()` 额外包含：

- 已观察文件与当时 SHA-256；
- 本产品实际改变的路径与新 SHA-256；
- baseline/current 的有界确定性 tree digest、文件/字节数、捕获时间与完整性；
- 每条已 dispatch 命令的 mode、cwd、timeout、digest、exit/duration、cancel/timeout、opaque
  artifact、settlement/execution occurrence facts 与执行前后 tree digest；
- 最近一次成功验证绑定的工作区摘要，以及 `CURRENT / STALE / UNKNOWN / NONE` 关系；
- patch crash recovery 的 operation、最后步骤、affected files、expected/actual hashes 和裁决原因；
- 取证时的当前 Git 状态。

环境变量值不写入结果或 evidence；command digest 会绑定实际值，以便判断两次执行环境是否相同。
Evidence 最多保留 4,096 个 observed/changed path 和 256 条 command metadata，超限分别显式
标记 `*Truncated`；命令正文只存在当次 `ToolResult` 与有界 artifact，不在 workspace evidence 中
重复常驻。Git status 失败时 `dirtyKnown=false` 且 `dirty=null`，不会把未知误写为 clean。
默认 artifact 目录是 owner-private 临时目录，`close()` 不删除它；到期后读取 fail closed，Store reopen
会删除合法到期 data/metadata pair，未知或损坏 sidecar 留给宿主诊断。宿主仍拥有 retention 选择、加密
和额外清理策略。
若 artifact 放在 workspace 内，模型文件工具仍拒绝读取或修改该目录。

当前 evidence 是产品内部 JSON，不冻结为新的平台 DTO。它证明“观察和执行过什么”，不自动证明
业务需求已满足。完成结论仍需要 Runtime 无 unresolved UNKNOWN、必要验证命令成功，以及宿主对
diff/策略的判断。

## 5. Workspace authority 与 CommandRunner 边界

- `readOnly()` 是 Code 对 workspace 写权限的唯一权威：工具 schema 保持稳定，但 patch/command 在任何
  副作用前拒绝；
- `CodeWorkspace` 默认使用 `CommandRunner.unconfinedHost()`，仅适合受信任的命令。它提供临时 HOME 及受限环境变量，但报告 `boundary=UNCONFINED`。
- `isolateCommandsLocally()` 在 macOS 上选择 Seatbelt，在 Linux 上选择 bubblewrap。写入限于工作区及私有执行目录，禁止联网并保护 Git 等控制元数据。构造时检查沙箱启动程序，实际执行原命令前应用隔离策略。不支持的平台或隔离失败时，不会自动回退到无隔离执行。该方式不能提供持久化清理凭证。
- `isolateCommandsInContainer(runtime, imageDigestReference, platform)` 选择 OCI 执行器。四参数重载接受 `/workspace` 或 `/testbed`，五参数重载接受有界的 `OciResourceLimits`。需要恢复命令执行时，必须使用该方式。

`CodeWorkspace` 提供明确的隔离选项，不开放通用执行插件接口。OCI 选择器要求绝对可信 Docker/Podman client、lowercase
digest-pinned image 与显式 Linux platform；固定 no-network/read-only-root/cap-drop/no-new-privileges/init/non-root policy，
CPU、memory、PID 使用同一有界资源档案，并固定 `GIT_OPTIONAL_LOCKS=0`、`GIT_TERMINAL_PROMPT=0` 以阻止
可选 index refresh 与交互提示。初始化会把当前 Docker unix endpoint，或 Podman unix/loopback Machine SSH
endpoint 与 identity 固定为显式参数；远端连接拒绝。随后在同一 image/connection 上执行随机双向 sentinel，
证明 daemon 看到的 workspace 与宿主是同一绑定；根 `.git`/worktree metadata 以只读 overlay 重新挂载，
控制面 HOME、配置及身份不进入工作负载。`oci-command-v5` 策略指纹绑定上述事实；10 秒创建握手在启动前持久化原容器 ID。若已可能发出启动请求，清理必须取得退出凭证，再非强制删除，并确认按原 ID 查询的容器列表为空。清理未确认时工作区仍被占用。完整状态机、测试事实和未证明边界见
[Execution Reliability & Recovery](EXECUTION_RELIABILITY.zh.md)。

第一方产品通过 App Protocol 的 `RunCollaborationMode` 提供 `DEFAULT` / `PLAN`，其中 PLAN 仅在 Host 声明 `PLAN_RUNS` 时准入。
`ProductToolPolicy` 在 Effect 与审批判断前禁止 PLAN 修改工作区或执行命令。本地宿主还会在工作区执行层禁用命令派发；未配置 OCI 时，不要求本地命令运行器。因此 Windows 原生环境可进行只读规划，但这不代表已经支持 Windows 命令沙箱。底层 `readOnly()` 仍是 CodeWorkspace 的窄权限机制，不能代替协议中的用户协作意图。

一次真实修改若只缺当前验证，`CodeAgentService` 会暴露有界 `CodeDeliveryRecoveryState`：原始和当前 path
facts 加完整 workspace tree digest。显式恢复在 Provider 构造前复核全部事实，将 carried prior change 与本轮
change 合并，再要求当前验证覆盖 union；因此 verify-only 任务可以完成原改动而不制造无关 edit。任何 workspace
漂移、partial tree 或 path mismatch 都拒绝，普通 continuation 也不能越过待验证交付。

忽略规则变化可能让原有文件重新可见，也可能隐藏已记录的变更。仅凭过滤后的清单缺少某条路径，无法证明文件由本次任务创建或删除。
证据不完整时会阻止自动恢复。撤销前先核对预期内容和执行权限，随后恢复原状态。旧版检查点缺少必要证据时，需要人工检查工作区。

Product Host 还为每个 Session-bound 可写任务安装同步 delivery checkpoint。`apply_patch` 完成提交与哈希复核、
或已 dispatch command 记录当前 settlement 后，必须先捕获完整当前树并原子发布 outstanding change，Tool
result 才能返回 Runtime 并触发下一次 Provider 请求；非零命令同样适用，因为它仍可能改动 workspace。捕获或
发布失败返回 `UNKNOWN/code.delivery-checkpoint-failed` 并停止自动继续。中断源的 exact state 会转移到显式
`RECOVERY` target，恢复 run 可只验证、不重放写入；这不是任意进程 checkpoint 或命令 exactly-once。

同一个模型 Tool batch 还具有最小 mutation dependency barrier：任一 WRITE 返回非成功后，后续 WRITE
（包括可能修改 workspace 的 `run_command`）以
`TOOL_BATCH_SKIPPED_AFTER_WRITE_FAILURE` 闭合而不 dispatch；已准入的 READ_ONLY 诊断仍可继续。整批 preflight、
审批与 transcript 原子 append 不变，没有引入 DAG scheduler。

## 6. 已验证边界

已有自动化覆盖下列语义；具体用例数量与执行结果以对应源码版本的测试报告为准：

- 默认 JSON 工具面通过真实 `AgentLoopRunner` 的 model → tool → model 闭环，其中发现链路真实执行
  `list_files → read_file → final`；
- 打包 Product Host 的 schema-v21 smoke 在临时 workspace 创建 root `.gitignore` 与被忽略的同名
  `README.md`，真实 Tool result 只返回根文件，并校验 policy/coverage/files/rules 后才允许 24-request 闭环通过；
- `list_files` 覆盖根/递归 glob、稳定排序、result/depth 截断、只读准入与显式 coverage；list/search
  共用规则测试覆盖 root/nested、negation、anchored/directory/basename/`**`/bracket、显式 ignored root、
  BOM/非法 UTF-8/oversized/symlink、加载后变化与原先不存在文件出现的竞态；
- product service 是一次性 evidence scope，拒绝跨任务复用累计 workspace 事实；
- 第二个 service 可只运行当前 compile 来完成 carried prior change；完整 workspace 漂移会在 model/Provider
  边界前拒绝，且不会把旧验证或新 baseline 冒充为交付证据；
- 路径穿越、符号链接、binary、artifact 与 `.git` 排除；
- read byte/line 截断、LF/CRLF/CR/混合/空文件/无尾换行原样窗口、UTF-8 code-point
  截断、完整行尾事实与 SHA-256；
- 确定性 literal search、RE2/J regex、灾难性回溯反例、10,001 候选的全局稳定 top-K、binary/非法 UTF-8/
  oversized/unreadable、match/output/deadline 上限、覆盖度与无线程泄漏；
- 多文件 patch 全量 preflight、每文件写前重检、创建/更新、歧义/重叠、无局部写；
- 归一化后指向同一目标的路径 alias 在任何写入前拒绝；
- 两文件提交中取消后的确定性回滚；外部覆盖导致回滚不可证明时返回 UNKNOWN 且保留外部内容；
- argv、显式 shell、受限 env、直接 Git guardrail 与 shell argv bypass；
- 非零退出的 stdout/stderr 证据；400 KiB 输出的可见截断和 artifact 保留；
- dispatch 前 deadline、timeout/cancel 后 child 清理；close 后拒绝新调用；
- dispatch 边界丢失 process handle 时显式 `dispatchStatus=UNKNOWN / START_OUTCOME_UNKNOWN`；
- executable/cwd/POSIX permission 的 dispatch 前分类；stdout/stderr reader、artifact write、workspace
  capture、dispatch 后异常与线程 interrupt 的故障注入；
- head+tail omission、有效 UTF-8 多字节边界、missing/digest mismatch/expiry/range artifact、provenance
  occurrence 绑定与 reopen 到期回收，以及大输出不进入下一 Model Context；
- cancel 的 UNKNOWN settlement evidence、存活 child 的 UNKNOWN 与回收、observed-tree/guaranteed-clean
  区分、settlement history/exact occurrence execution facts、成功验证的 tree 绑定及
  后续修改自动 `STALE`；
- 两个 file commit point 的 crash/reopen、完成识别、前缀回滚、journal 写失败 reconcile、
  外部内容变化与父目录符号链接攻击不覆盖、UNKNOWN 跨多次重启持续阻断；
- 真实 missing path→correct read、stale SHA→reread→patch、ambiguous context→exact patch、
  command exit 7→patch→command pass 四条 model 自纠错闭环；
- 宿主 artifact 目录权限保持不变；evidence 元数据有界且不重复保存命令正文输出；
- Maven wrapper/multi-module baseline 与 validation suggestion。
- root/nested `AGENTS.md` 的确定顺序、scope/precedence、安全标签、task snapshot 稳定性；符号链接 escape、
  oversized、aggregate cap、非法 UTF-8 和控制字符均显式 incomplete 且不泄漏原文；Product Host 另证明
  Provider 可见而物理 Session 文件不可见；
- `CodeAgentService` 对 no-change、unverified change、current validation、UNKNOWN 与 evidence scope
  复用进行产品级准入测试；普通成功命令不能建立 verification；任务基线/当前树差分纳入命令创建的
  源码并排除已回滚修改，Maven/Gradle/Javac/exact `git diff --check` 只有覆盖全部实际变更路径时才准入；
- `CodeAgentRun` 保留 Runtime 分配的 run identity、事件、steer/follow-up/abort 与同一次产品 outcome，
  App/CLI 无需复制第二个运行状态机；公开 artifact page 在 workspace 关闭后仍按 opaque URI 可读，且
  返回 defensive bytes、完整 digest 和 snapshot identity，底层内容被篡改后 fail closed。
- OCI runner 对普通 workspace 映射 `/workspace`，对 PolyBench task-image workspace 精确映射
  `/testbed`；其他容器绝对路径在创建 workspace 前 fail closed，container path 同时进入 evidence 与
  fingerprint。

这些测试证明 Host 实现语义与 OCI 控制面 argv/握手/清理的 synthetic fixture，不替代真实容器引擎、
真实 Provider、跨平台隔离、真实 JVM task 执行结果或无人值守安全评测。
基础设施自测的 `model_results=0` 明确表示没有评估模型任务质量。

## 7. 使用限制与评测

本地编码目前为开发者预览版。真实任务效果、隔离和分发需要分别验证：

1. 对冻结的公开 development corpus 核实每个实际任务的 image digest、tracked drift、
   离线依赖和 fresh-container verifier；在独立许可复核后才能使用外部 evaluator。
   必须另外建立独立封存的 held-out，不能把公开任务改名作为私有评测。
2. 在相同模型、预算、任务和隔离信封下，对比最小工具基线、明确的 shell 基线和所选完整产品；
   保留成功、失败、UNKNOWN、人工修正、所有调用、token 和耗时，不把单个 probe 作为横评。
3. 收集真实 Maven/Gradle 故障与结构化诊断；只有数据证明命令选择是主要失败源时，
   才引入 Maven Invoker / Gradle Tooling API。
4. 分别在声明支持的 Linux/macOS Docker/Podman 和 Windows 隔离环境中验证
   network、rootfs、capability、resource、uid、mount、凭据与强制清理。
   Host Java 清理仍是 best-effort；synthetic fixture 和单个引擎样本不授予跨平台保证。
5. 只有 symbol/reference 缺失显著影响成功率时才加入 JDT LS；
   只有迁移任务证明收益时才加入 OpenRewrite，并保持可替换的产品边界。
6. 在冻结 corpus 达到至少 70% 无人工修改通过、100% 无自动 Git 发布，
   且每个成功都有匹配 diff 与 command evidence 前，不标为稳定产品。

工作区、命令执行及持久恢复保持独立。普通 shell 命令在崩溃后不能直接认定为可安全重放。
评测方法与许可证边界见 [HarnessBench](HARNESSBENCH.zh.md) 和[安全政策](../../SECURITY.zh.md)。
