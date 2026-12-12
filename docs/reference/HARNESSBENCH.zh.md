# HarnessBench 评测契约（v1）

[English](HARNESSBENCH.md) | 简体中文

HarnessBench 用于在受控条件下比较编码 Agent。它保存适配器实际提交的代码，通过独立测试检查是否解决任务，并统计所有尝试消耗的资源。具体命令、配置及实验方法见[运行指南](../../evals/code/README.zh.md)。

这是仓库内的开发者预览评测工具，不是生产运行时、会话存储、模型路由、沙箱或公开排行榜。

## 1. 目标

新增工具、仓库索引、技能、上下文投影或审查能力时，应检验它是否真的帮助 Agent 解决任务。比较 Harness 时，除拟验证的改动外，其他条件保持一致：

```text
same source + same prompt + same model/provider + same seed/budget/environment

minimal baseline
vs
one isolated candidate change
```

只有开发集及独立留出集都满足准入条件，才将策略设为默认。功能已经实现或演示成功，不等于任务效果得到改善。

## 2. 边界

评测工具不依赖数据库或常驻服务。每次运行在调用者指定的新输出目录中保存工作区、临时文件、有大小限制的日志、轨迹和 `result.json`，拒绝覆盖已有目录。它不修改产品会话记录，也不重新解释运行结果。

```text
frozen task manifest
       │
       ├── exact argv adapter ──► bounded trajectory/logs
       │
       └── independent verification ──► behavior + changed-path evidence
                                      │
                                      ▼
                                 result.json
```

适配器作为独立进程运行。退出后，评测器记录提交内容和轨迹。普通验证使用独立的工作区副本，PolyBench 使用新建的任务容器。独立测试结果及改动路径规则决定提交是否解决问题。

## 3. 冻结任务

Manifest v1 记录每个任务的 ID、类型、语言、构建系统、测试材料或源码版本、文件树 SHA-256、精确提示词字节、时间/输出/轨迹限制、验证命令参数、必须/允许/禁止修改的路径，以及来源、训练污染风险和基准资格。

JSON 无效或有重复键、未知字段、路径越界、摘要不符、缺少提示词或预算无效时，执行前拒绝。任务通过行为测试及路径限制来判断成功，不要求与参考实现完全相同。

公开开发语料 `polybench-java-development-v1.lock.json` 固定六个仓库中的 30 个 Java 任务，包括 17 个缺陷修复、8 个功能和 5 个重构。清单固定数据集大小及 SHA-256、评测器版本、各基准提交和 linux/amd64 镜像摘要。物化只保留原问题、验证用测试补丁、F2P/P2P 及评测配置，不保留参考实现补丁。公开任务有训练污染风险，不适合作为独立留出集得分。

## 4. Adapter 与环境

评测器直接执行 argv，不经过 shell，并提供：

```text
HARNESSBENCH_RUN_ID
HARNESSBENCH_TASK_ID
HARNESSBENCH_WORKSPACE
HARNESSBENCH_PROMPT_FILE
HARNESSBENCH_TRAJECTORY_FILE
HARNESSBENCH_MODEL_ID
HARNESSBENCH_SEED
```

默认继承 PATH、JAVA_HOME、locale 及必要系统变量，HOME/TMPDIR 位于本次输出目录。通过 `--allow-env` 逐一允许额外变量，记录变量名而非值。明确记录 Harness 版本、执行与网络策略和工具链标识。

普通适配器及宿主验证命令不会自动受到沙箱隔离。可选 Product OCI 后端隔离 Agent 命令，而不是所有评测进程。PolyBench 准备器从固定镜像创建无网络、无宿主挂载、无模型密钥的临时容器，核对基准提交，在可丢弃层内清除镜像构建遗留的文件修改，再有界复制干净 Git 工作区，并在工作区外准备带摘要的 Maven 缓存。验证在另一个新容器中进行。

固定 Dockerfile 的静态检查预计 30 个任务中 23 个包含 Maven 缓存，7 个需单独准备，8 个有构建时文件改动。这是准备条件，不是试验通过。缺少依赖时使用已验证的[任务专用 Maven 补全制品](../../evals/code/README.zh.md#polybench-开发任务)，不要在离线试验中开启网络。原生 Linux 或已有容器引擎即可；恶意仓库隔离需要实际验证，不能由合成命令参数测试代替。

## 5. Trajectory v1

轨迹是适配器观察日志，不是会话记录。每行严格 JSON，包含 `schemaVersion=1`、原 `runId` 及从 1 开始连续递增的 `sequence`。事件类型为：

```text
run.started
model.request / model.response
tool.started / tool.finished
usage
manual.intervention
operation.unknown
run.completed / run.failed
```

默认上限为每文件 4 MiB、每行 256 KiB、每次 10,000 个事件。首条必须是 `run.started`，末条必须为终态。将产品事件映射到轨迹并不会改变原 Effect 或 UNKNOWN 含义。

项目自带的 App 适配器为对应模型响应附加不含内容正文的 Context Manifest。它保留摘要、来源标识和消息/上下文/投影标记/工具数量，不保存提示词、代码、工具输出或续接正文。需要检查被投影的工具结果时，Product Host 提供 `context_inspect`：按 toolCallId 和 UTF-8 字节偏移分页读取原文，也可在该结果内按有界字面量查询定位。不使用正则、不跨 Session、不把原文放进清单。

## 6. 成功和指标

只有同时满足以下条件，任务才记为 `verifiedTaskSuccess=true`：

1. 适配器正常启动、未超时且退出码为 0。
2. 通用宿主验证中，每条独立验证命令均正常启动、未超时且退出码为 0。
3. 完成要求的修改，未修改禁止或范围外路径。
4. 轨迹大小、标识、顺序及终态格式均有效。
5. 轨迹以 `run.completed` 结束，且没有人工介入或结果未知的操作。

通用归档读取器复核任务契约摘要、计划命令数量、展开后的参数和工作目录、进程结果、适用的输入检查点、路径策略和原始轨迹。无法复核的成功声明记为 `successEvidenceUnverified`，仍计入分母。PolyBench 还要求只修改模块 `src/main/java` 下的 Java 生产源码。

提示词按精确 UTF-8 字节传入，仅用去除首尾空白后的视图检查是否为空；另保存实际提交文本摘要。

报告记录成功、耗时、退出及超时、有限日志摘要、用量和上报标记、工具调用及失败、UNKNOWN、人工介入、改动及输入指纹。每次模型调用还保留 run/turn/model、token/缓存/推理用量、首次输出延迟、完成耗时、终态、请求形状、不含正文的上下文清单及对应投影回执。默认保留最近最多 128 次调用并报告省略数量。上下文统计包括清单覆盖、不同摘要、来源、投影标记数量及最后清单。指标不保留提示词或响应正文。

默认 `same-model` 比较配对任务和试验标识，要求模型、服务及执行条件一致，任一侧缺少结果即失败。显式 `recommended-config` 轨道也允许模型或服务不同，因此只能比较整套系统，不能归因于 Harness 本身。

工具接口实验声明实验 ID、一个变量及不同实验组。通用变量限定为 edit-dialect、read-representation、search-representation、tool-disclosure、context-projection、compaction。配对检查声明及其他必需输入，还需要检查真实源码差异，确认只改变拟验证的变量。

## 7. 验证范围与准入条件

### 报告能说明什么

`scripts/verify-harnessbench.sh` 检查清单及测试材料摘要、合成配对试验、Java 行为验证、改动记录，以及即使测试通过仍拒绝越界修改的行为。该冒烟测试报告 `model_results=0`。

App Protocol 适配器读取累计终态用量，事件投影完整时核对各轮次之和。未报告缓存或推理 token 不当作已上报的零。`usageComplete` 要求输入、缓存输入、输出、推理和费用五项完整；`runtimeUsageComplete` 仅覆盖运行时声明的输入/输出/费用。通用比较和 DeepSeek 配对共用 `efficiency_metrics.py`。缺少必需数据或成功数为零时，相应比率为 null；失败尝试也计入分子。

产品完成与验证解决问题是两回事。`productCompletedRuns`、`behaviorResolvedRuns` 和 `resolvedBehaviorWithoutProductCompletionRuns` 用于定位失败环节。补丁通过行为验证但产品 Run 失败，仍不算成功任务。

### 如何进行实际比较

DeepSeek 控制器通过项目自带 App 适配器运行 Product，初始化后检查实际模型服务、模型及推理配置。Maven 预构建剥离模型凭据，实际适配器只收到显式允许的凭据。合成控制逻辑测试不发起付费调用。

默认策略拒绝任务回归、UNKNOWN、人工介入、必需用量不完整及标识或预算不匹配。只要最小基线至少解决一个任务，候选每解决任务的输入 token、总 token 和工具调用数就不得变差。基线零成功时比率没有分母；候选可以基于真实成功继续准入，但仍要满足其他条件。不适合设为默认的实验结果也应保留。

公开 PolyBench 只用于开发，`benchmarkEligible=false`。留出集执行要求摘要有效的 `--development-evidence`，至少覆盖五个通过适用开发门禁的任务，模型及双方 Harness 标识一致；还需要仓库外独立的 `--held-out-attestation`。最终裁决再次核对候选标识。见[私有语料封存说明](../../evals/code/README.zh.md#provider-配对控制器)。

比较实际累计 Run 预算，而不只比较单次输出上限：模型轮次、输入输出 token、工具调用、输入输出字符和运行时长需要可比。无法证明预算时可保留 `observedQualityPassed`，但 `budgetComparability.status=UNVERIFIED` 且 `passed=false`。自行声明标志不能代替证明。提前固定执行顺序、缓存状态和单一实验变量；保留失败并核实机制真实生效。

两个 PolyBench 适配器使用相同固定摘要镜像、平台、/testbed、离线策略、CPU/内存/PID 限制及独立新容器验证。最小基线使用独立 OCI shell 实现，不复用 Product 工具。命令根目录只读，使用受控可写挂载、凭据隔离、容器 ID 及删除核验。配对代码只排除六个实验组标识字段：`harness`、`harnessRevision`、`variant`、`adapterCommandTemplateSha256`、`adapterProgramSha256`、`adapterInputsSha256`；同时规范化声明的实验组，以及推理强度实验的服务指纹。其他执行条件必须一致。两次试验都要完成结算、匹配预期模型配置、报告非零输入输出用量且 `modelResults=1`；基础设施失败使整组证据无法通过。保留各任务原试验摘要。

以下为真实开发评测命令，需要自行准备容器引擎和模型凭据：

```bash
python3 evals/code/deepseek_pair.py run-polybench \
  --materialized <materialized-public-development-corpus> \
  --task <instance-id> \
  --offline-evidence <task-offline-envelope.json> \
  --runtime </absolute/path/to/docker-or-podman> \
  --model deepseek-flash --reasoning-effort high \
  --max-output-tokens 131072 --execution-profile polybench-unattended \
  --credential-file </absolute/path/to/deepseek.key> \
  --output <new-paired-evidence-directory> \
  --provider-fingerprint <reviewed-provider-endpoint-revision> \
  --toolchain-fingerprint <reviewed-jdk-bun-maven-revision> \
  --baseline-revision <minimal-baseline-source-revision> \
  --candidate-revision <longo-product-source-revision>
```

这里使用 PolyBench 默认配置（deepseek-flash、high、131072、polybench-unattended）。每个任务都需要独立的 `--offline-evidence`。输出上限针对单次模型请求，不是整个实验；通过 `LONGO_MAX_OUTPUT_TOKENS` 传给适配器，冲突的环境变量被拒绝。凭据可来自当前用户拥有、非符号链接、无组及其他用户权限、只含一行 UTF-8 密钥的普通文件，或 CI 环境。离线验证后也可以使用非交互管道：

```bash
security find-generic-password -w -s longo-deepseek |
  python3 evals/code/deepseek_pair.py run-polybench ... --credential-stdin
```

`--credential-stdin`、`--credential-file` 与 DEEPSEEK_API_KEY 互斥。密钥及凭据路径不写入证据，不需要交互式终端或明文临时文件。

### PolyBench 如何验证试验

外部语料检查物化 30 个固定任务，核对选择记录、源码版本、镜像摘要、测试材料及 Dockerfile 准备条件。每份契约经过评测器解析，每份测试补丁经过隐藏测试路径解析。不拉取大型镜像、不运行模型。

`polybench_evaluator.py` 只接受任务指定 GHCR 镜像摘要和 linux/amd64。验证器无网络、无宿主挂载，移除 Linux capabilities，启用 no-new-privileges 并限制资源。先应用测试补丁再应用候选补丁，在 /testbed 执行固定命令。成功要求完整可解析的 Surefire XML、每个 F2P/P2P 均有通过记录、无构建失败；缺失或跳过 P2P 不算通过。固定上游评分器没有直接将进程退出码计入 resolved，本地保留该事实及额外 XML/构建证据。补丁无法应用或测试失败是未解决结果；引擎、控制或清理故障属于基础设施失败。可丢弃根目录层允许构建，结算前要求 `rm --force --volumes` 得到成功确认。这是独立评测容器的清理规则，不是 Product 命令执行的持久恢复契约；后者要求原执行域的退出证据、非强制删除及原容器 ID 的不存在确认。

工作区准备器检查基准，在临时层消除构建改动，再复制有上限的干净源码和 Maven 缓存（或已验证补全制品），拒绝无效缓存路径、摘要或未确认删除。试验检查 .git 元数据不变，使用可信宿主 Git 和明确 work-tree/git-dir 提取补丁，不读取全局及系统 Git 配置。修改验证用测试路径视为越界。比较指纹绑定任务、镜像、提示词、模型、适配器、缓存、引擎、资源及宿主事实。`--model-executed` 是操作者声明，不是加密的模型服务回执，还必须有完整模型事件及非零输入输出用量。

评测器、工作区和试验脚本使用受控模拟引擎或本地测试材料，验证命令参数、缓存、顺序、路径、失败分类、资源回执及清理。试验还覆盖 podman 指向 podman-remote 的符号链接、Git 元数据篡改、测试越界修改、适配器退出码 7 及用量缺失。这些测试不是实际模型得分。还需在目标平台核实实际引擎、原源码不变、资源及清理。

## 8. 实际评测要求

发布模型或 Harness 比较结果前，保留原任务日程、源码和制品版本、输入摘要及所有结果。核实基线确实未解决任务、独立验证有效且修改范围固定。开发通过后才运行独立留出集。真实模型效果、合成运行器测试、真实平台验证和协议一致性分别报告。无模型费用的检查见[统一评测入口](EVALUATION_BASELINE.zh.md)。

## 9. 复现

```bash
scripts/verify-harnessbench.sh
scripts/verify-harnessbench-external-corpus.sh
scripts/verify-harnessbench-evaluator.sh
scripts/verify-harnessbench-workspace.sh
scripts/verify-harnessbench-offline-envelope.sh
scripts/verify-harnessbench-product-probe-stage.sh
scripts/verify-harnessbench-trial.sh
scripts/verify-deepseek-pair.sh
```

离线检查准备工作区及缓存，并通过固定的非语义标记补丁运行独立验证。要求 Maven 配置与离线策略匹配、XML 完整保留且重新解析、所有预期测试均有结果、至少一个 F2P 仍失败、所有 P2P 通过、无构建失败且清理确认。它只检查准备情况，不判断任务成功，报告 `modelResults=0`。

对已经准备好的工作区和缓存，可运行 Product 命令边界探针：

```bash
scripts/run-harnessbench-real-product-probe.sh \
  --runtime /absolute/path/to/podman \
  --image 'ghcr.io/timesler/swe-polybench.eval.x86_64.google__gson-2134@sha256:505b01f5db0005d15d2b33d23f3aaa3e51febf782060d3dfbe877ff5a7e18d9a' \
  --platform linux/amd64 \
  --workspace /absolute/path/to/prepared/workspace \
  --artifacts /absolute/path/to/prepared/agent-artifacts \
  --base-commit 96ab171eb48dcea94fd9b8f425f65c531e6c3aad \
  --maven-settings-sha256 99161362cd9f7f34b76b62d3e417d09e85907c11075321e12756b3c2cfbe3c0a \
  --output /new/path/product-command.json
```

脚本使用已有引擎，不安装或管理虚拟机。它将工作区及制品复制至可丢弃目录，并检查原文件保持不变。生成的离线证据可用 `polybench_offline_admission.py` 在没有容器引擎的机器上核验及汇总。

通用评测命令：

```bash
python3 evals/code/harnessbench.py validate --manifest <manifest>
python3 evals/code/harnessbench.py run ... --adapter-argv '["executable","arg"]'
python3 evals/code/harnessbench.py compare --baseline <dir> --candidate <dir>
```

单变量工具接口实验还需要：

```bash
--experiment-id <stable-id> \
--experiment-variable <edit-dialect|read-representation|search-representation|tool-disclosure|context-projection|compaction> \
--experiment-arm <arm-id>
```
