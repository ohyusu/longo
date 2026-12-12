# Longo Code HarnessBench

[English](README.md) | 简体中文

HarnessBench 在固定工作区中运行编码任务，记录适配器的执行轨迹和提交改动，再通过独立验证器检查结果。第一次使用时，无须模型 API 密钥：在仓库根目录使用 Python 3.10+ 和 JDK 运行 `smoke-v1` 的确定性测试：

```bash
scripts/verify-harnessbench.sh
```

开发集和留出集任务必须使用不可变源码版本或经过审查的源码归档。记录任务来源及训练污染风险。比较报告固定任务、精确 UTF-8 提示词、模型、服务、随机种子、预算、执行及网络策略和工具链；两组可以使用不同 Harness 版本。

提示词按原字节传入，不裁剪空白或转换换行。产品正常完成（`run.completed`）和独立验证通过都是任务成功的必要条件。

通用 `run` 在适配器退出时捕获提交改动和轨迹，保留在 `workspace/` 中；验证在独立的 `verification/workspace/` 副本中运行，使用复制后的轨迹。比较指纹记录这一快照阶段。

## 比较轨道与任务验收

生成比较报告时选择轨道：

```bash
python3 evals/code/harnessbench.py compare \
  --baseline /absolute/baseline --candidate /absolute/candidate \
  --track same-model --output /absolute/new-same-model-report.json

python3 evals/code/harnessbench.py compare \
  --baseline /absolute/baseline --candidate /absolute/candidate \
  --track recommended-config --output /absolute/new-system-report.json
```

| 轨道 | 允许变化的条件 | 适用场景 |
|---|---|---|
| `same-model`（默认） | Harness 实现、版本及变体 | 固定任务、提示词、模型服务及资源，只比较 Harness 改动 |
| `recommended-config` | 上述条件加 `modelId`、`providerFingerprint` | 比较两套完整系统；不能把模型差异归因于 Harness |

系统配置比较保留双方原始指纹，其余任务材料、提示词、种子、预算、执行策略、网络、工具链及宿主信息必须匹配。每组每个任务及试验只允许一套配置。运行前固定源码、版本、适配器命令、日程及验证器。该轨道不接受单变量实验元数据。

`unverifiedCompletions` 将产品正常完成但未被独立验证为成功的结果分为：

- `verificationFailed`：所有验证命令均正常结束，至少一条退出码非零，保留的验证结论与之相符。退出码不能单独说明缺陷的具体原因。
- `verificationUnknown`：没有验证命令、启动失败、超时、信号终止、结果记录无效或无法获得结论。证据不足不等于验证已经失败。
- `verificationPassed`：独立命令通过，但其他条件未满足，例如适配器失败、轨迹无效或路径越界。

所有尝试（包括失败）均计入用量、耗时及费用。缺少价格时，每解决任务费用未知。比较拒绝任何一组缺少的试验；保留完整预定日程及原始结果，才能发现两组同时遗漏的试验。

`scripts/verify-harnessbench.sh` 覆盖结果分类、配对及路径规则，`harnessbench_input_guard_test.py` 使用两个模拟适配器检查锁定输入和实际捕获文件。Durable WRITE 与 Session 恢复由 `scripts/verify-adversarial-reliability.sh` 单独验证。

对于需要修改代码的任务，将 `--require-workspace-change` 加入 App Protocol 适配器参数。该选项写入起始轨迹，并随 `run/start` 发送；将它和其他试验条件一同固定。只读或通用任务不必使用此选项。独立测试仍是判断问题是否解决的依据。

## Provider 配对控制器

`deepseek_pair.py` 规划、执行和比较 DeepSeek 试验。默认 `deepseek-flash`，`--model` 还可以选择 `deepseek-v4-flash`、`deepseek-v4-pro`。固定请求预算的计量试验要求 `deepseek-flash`。候选使用 Product Host 的实际服务、模型及推理配置。任务 ID 只能是单个路径组成部分。

规划、执行和裁决使用 Python 3.10+。通过 `PYTHON` 指定检查脚本使用的解释器：

```bash
PYTHON=python3.12 scripts/verify-deepseek-pair.sh
python3.12 evals/code/deepseek_pair.py plan --help
python3.12 evals/code/deepseek_pair.py run --help
python3.12 evals/code/deepseek_pair.py seal-held-out --help
python3.12 evals/code/deepseek_pair.py adjudicate --help
python3.12 evals/code/deepseek_pair.py adjudicate-ablation --help
```

留出集执行前，必须提供摘要有效的开发集 `pair-result.json`（`--development-evidence`）及位于仓库外的 `--held-out-attestation`。开发结果至少覆盖五个满足相应质量和效率条件的任务，模型与双方 Harness 标识必须一致；最终裁决再次核对候选标识。

由独立语料维护者在执行前封存清单、准确提示词、仓库及验证材料。清单和证明文件均留在仓库外。通过重复 `--task` 指定子集，或省略该选项封存全部任务：

```bash
python3 evals/code/deepseek_pair.py seal-held-out \
  --manifest /absolute/private-suite/manifest.json \
  --issuer independent-eval-owner \
  --output /absolute/private-suite/held-out-attestation.json \
  --confirm-independent-source \
  --confirm-private-source \
  --confirm-candidate-unseen-before-freeze \
  --confirm-verifier-sealed-before-execution
```

签发者确认任务来源独立且私有、候选在封存前未接触语料、验证器在执行前已固定。脚本按摘要绑定所选材料，创建权限为 0600 的新证明文件，不覆盖已有文件。输出目录保留完整试验日程、轨迹及验证结果。

PolyBench 的最小 shell 基线与 Product 使用相同镜像、平台、工作区、资源和清理条件。

工具接口实验需要稳定实验 ID、一个枚举变量及实验组，比较要求同实验 ID/变量、不同组，并保持其他条件一致。DeepSeek Product 支持上下文投影、请求结构、只读批次调度、验证引导及推理强度的单变量对照。通用 HarnessBench 还记录编辑方式、读取/搜索表示、工具披露和压缩实验。

适配器作为独立进程运行。评测器通过 `HARNESSBENCH_*` 传入任务信息，使用独立 HOME，只继承基本环境和 `--allow-env` 允许的变量。适配器写入连续序号的 v1 JSONL 轨迹。通用冒烟验证在宿主运行，PolyBench 命令及验证在固定摘要镜像的 `/testbed` 中执行。

## 用量与耗时

每个 `provider/usage` 事件描述一次逻辑模型调用，包括辅助调用及失败调用。输入、缓存输入、输出、推理 token 和十进制费用分别有上报标记。App Protocol 适配器读取终态累计用量；事件投影完整时拒绝重复调用及总量不一致。费用来自终态用量及独立模型服务计量器。

`logicalModelCalls` 统计进入 `model.generate` 的次数，包含失败和摘要调用；内部实际重试不增加逻辑调用数。无法取得准确计数时不生成每解决任务的比率。`usageComplete` 要求五个用量维度完整，`runtimeUsageComplete` 保留运行时对输入/输出/费用的较窄声明。

`efficiency_metrics.py` 统一计算缓存命中率、每解决任务的输入/输出/总 token、费用、工具及模型调用次数、Agent 耗时，以及每小时解决任务数。失败尝试也计入分子；缺少必需值或成功数为零时，受影响的比率为 `null`。`toolCallsByName` 的总和必须等于工具调用总数。

项目自带适配器的 Agent 耗时截至运行时终态，不包含拆除、重启恢复检查或独立评分。没有内部时钟的适配器标明使用进程耗时；另记录端到端耗时。

`contentFreeToolInputReuse` 统计同一 Run 内精确工具输入的重复，包括成功后重复调用。适配器使用每次新建、不保存的 HMAC 密钥保护输入摘要，只记录本次运行内可比较的指纹、输入类型和字符数。字段缺失时该诊断不完整。

最小基线与 Product 的开发准入检查每解决任务的耗时及 token；双方价格完整时还要求费用不变差。价格部分缺失或不对称则不能通过。Product 单变量实验另查模型调用数、Agent 耗时及该变量的改善条件。

用量归因分为首次成功修改工作区之前、修改之后至 Java 接纳验证之前、验证之后。Product 适配器以不透明 `toolCallId` 关联终态中的验证记录。缺少相应边界时该阶段不可计算。这里只保存计数和标识，不保存提示词、命令及工具内容。

自带轨迹记录相对单调时钟。流式基线重组 SSE 文本、推理及按索引关联的工具调用增量，请求最终用量，并拒绝未正常结束的流。DeepSeek 缓存命中与未命中 token 都必须上报，且相加等于提示词 token。

里程碑包括首次模型输出、响应完成、首次成功改动、已接纳验证和运行时终态。`firstModelOutputMs` 从产品观察首个助手文本、工具调用增量或推理进度事件；`firstModelResponseMs` 记录响应完成。付费自带适配器两组均需要首个输出及实际终态。验证耗时必须与 Java 接纳的工具调用对应。

按 `toolCallId` 匹配工具开始和结束事件，得到工具活动总时长、最大并发数、首个工具时间及其余非工具时间；重叠区间只计一次。标识缺失或不匹配时不计算工具耗时。最小适配器先对外部调用 ID 做哈希再记录。

Product 记录 Java 已结算的重试次数、实际接纳的退避等待、有限错误码及模型首次事件/完成耗时的 p95 观察值；最小基线记录零重试。失败运行的总耗时及费用仍计入每解决任务指标。

如需排查成功编辑和已接纳验证之间的重复命令，可筛选保留的 Product 结果：

```bash
python3 evals/code/harnessbench.py screen-verification-detour \
  --results <product-results-directory> \
  --minimum-distinct-tasks 2
```

筛选要求成功编辑、之后存在已接纳验证，且中间至少一次成功命令；每个不同任务只计一次，不保存命令或模型正文。

缓存及费用测量可启用 `--provider-meter`。两组通过共同的 loopback 端点转发流式响应，记录汇总用量、代理路径延迟以及按消息角色和工具定义分组的请求字节数。不保存请求/响应内容、头部或内容摘要。

各任务、各组分别保存计量证据，任务间平衡执行顺序。缓存与费用准入至少两个任务，要求缓存输入和命中总量一致、价格完整及传输尝试已结算。提供当次有效费率、币种、来源及计价时段：

```bash
python3 evals/code/deepseek_pair.py plan \
  <required-corpus-and-profile-flags> \
  --pair-kind product-ablation \
  --experiment-id budget-aware-v1 \
  --experiment-variable context-projection \
  --baseline-arm capacity-v1 \
  --candidate-arm budget-aware-v1 \
  --provider-meter \
  --provider-upstream-base-url https://api.deepseek.com \
  --provider-price-uncached-input-per-million <active-rate> \
  --provider-price-cache-hit-per-million <active-rate> \
  --provider-price-output-per-million <active-rate> \
  --provider-price-currency USD \
  --provider-price-source https://api-docs.deepseek.com/quick_start/pricing \
  --provider-price-schedule <peak-or-off-peak-label>
```

请求前缀稳定性与工具结果投影是两个独立变量，不在同一付费试验中同时改变：

```bash
python3 evals/code/deepseek_pair.py plan \
  <required-corpus-and-profile-flags> \
  --pair-kind product-ablation \
  --experiment-id stable-task-prefix-v1 \
  --experiment-variable request-shape \
  --baseline-arm canonical-v1 \
  --candidate-arm stable-task-prefix-v1 \
  --provider-meter \
  <exact active pricing flags>
```

只读批次调度用于单独验证延迟。串行组禁用指定只读工具允许列表并使用一个工具许可；并行组仅允许连续的 `read_file`、`read_files`、`list_files`、`search_files`，仍按模型原顺序提交结果，WRITE 不与其并发：

```bash
python3 evals/code/deepseek_pair.py plan \
  <required-corpus-and-profile-flags> \
  --pair-kind product-ablation \
  --experiment-id parallel-read-batch-v1 \
  --experiment-variable read-batch \
  --baseline-arm serial-v1 \
  --candidate-arm parallel-read-batch-v1
```

推理强度实验使用同一 Product、模型、输出预算、任务及 OCI 条件，只改变 high/max。公开计划记录 `reasoningEffortByArm`，适配器分别绑定预期配置，读取凭据前拒绝冲突环境变量：

```bash
python3 evals/code/deepseek_pair.py plan-polybench \
  <required-corpus-and-profile-flags> \
  --pair-kind product-ablation \
  --experiment-id reasoning-high-vs-max-v1 \
  --experiment-variable reasoning-effort \
  --baseline-arm high \
  --candidate-arm max
```

推理强度准入要求解决更多任务、无任务回归、完整输入输出用量、无 UNKNOWN 或人工介入，且每解决任务的输入 token、总 token 和工具调用数不增加。报告还保留绝对耗时及费用差异。

汇总任务不重叠、执行顺序平衡且模型、Product、实验及语料标识一致的分片。聚合拒绝重复任务，逐份核验原 `trial.json` 和轨迹摘要并重算指标，相同有序输入产生相同结果：

```bash
python3 evals/code/deepseek_pair.py aggregate-reasoning-polybench \
  --pair-result /absolute/path/to/shard-a/pair-result.json \
  --pair-result /absolute/path/to/shard-b/pair-result.json \
  --purpose development \
  --output /absolute/path/to/development-pair-result.json
```

每个新分片至少包含两个任务，以平衡由 seed 决定的执行顺序。该命令只合并未启用 Provider meter 的推理强度实验；有定价的提示词或成本优化保留原完整配对试验。

若模型证据不完整，在原运行目录恢复已经完整核验的实验组，使原文件引用仍可迁移：

```bash
python3 evals/code/deepseek_pair.py recover-reasoning-polybench \
  --run-directory /absolute/path/to/paid-shard \
  --task <instance-id> \
  --purpose development \
  --output /absolute/path/to/paid-shard/recovered-observation.json
```

恢复后的严格子集保留原任务集合、排除项及 UNKNOWN，不可用于质量准入、事后挑选样本或推广策略。只有完整恢复的任务集合可以进入正常质量检查。每个源分片保留原 seed 及其执行顺序。

`--candidate-first-fail-fast` 用于 seed 决定候选先运行的单任务 Product 实验。候选失败时写入 `screening-rejection.json` 并停止，不再运行基线；成功则继续配对。PolyBench 在判定前必须同时确认 Product 终态与独立容器验证。

首次模型调用前的构建或 OCI 故障属于基础设施失败。计量器保留证据摘要，并报告 HarnessBench 与模型服务总量差异。上游 HTTP/1.1 测得的是代理路径延迟；原生 Java 延迟和吞吐应使用不经过代理的路径测量。

## PolyBench 开发任务

`corpus/polybench-java-development-v1.lock.json` 固定六个仓库中的 30 个公开 Java 开发任务。记录数据集和选择记录摘要、评测器版本、基准提交及逐任务 GHCR 镜像摘要。`scripts/verify-harnessbench-external-corpus.sh` 取回固定数据集，生成提示词及仅供验证的测试补丁，丢弃参考实现。公开任务不能作为独立留出集得分；外部材料保留各自许可证及文件声明。参见[评测工具与第三方许可证](../../SECURITY.zh.md#评测工具与第三方许可证)。

`polybench_evaluator.py` 独立实现固定 Java 任务评分规则，仅接受任务指定 GHCR `image@sha256` 和 `linux/amd64`。新建容器不联网、不挂载宿主目录、不携带模型凭据并移除 Linux capabilities。先应用验证测试补丁，再应用候选补丁，在 `/testbed` 执行固定命令并有界解析 Surefire XML。每个 F2P（原本失败、修复后应通过）和 P2P（原本通过、仍应通过）都需要实际通过记录。

`testEvidence.failedFailToPass` 记录报告失败或错误的 F2P；`unobservedFailToPass` 记录既无成功也无失败的 F2P（包括跳过和未运行）；`missingFailToPass` 包含所有尚未通过的 F2P。补丁无法应用、普通测试失败属于已经结算的未解决任务；引擎或控制故障属于基础设施失败。容器的临时根目录层可写，以支持 Maven/Gradle 构建及镜像内缓存。评测器创建的每个容器都要求 `rm --force --volumes` 成功确认，否则不能结算。这是独立验证器的规则，不适用于 Product 命令后端；后者按[执行可靠性契约](../../docs/reference/EXECUTION_RELIABILITY.zh.md)检查退出证据、非强制删除及原容器 ID 的不存在。

结果按 SHA-256 绑定物化元数据、所选记录集合及任务契约。外部语料检查用相同评测器解析全部 30 个任务，并用隐藏测试路径解析器检查每份测试补丁，使生成、修改范围和执行规则保持一致。

`polybench_workspace.py` 核对 `/testbed` 固定基准提交，在临时镜像层重置构建遗留的 tracked 修改，确认干净后有界复制工作区。Product Host 将它挂载到 `/testbed`，模型密钥留在宿主。

离线 Maven 依赖可来自镜像缓存或已核验的任务专用补全制品。缺少依赖时通过 `polybench_maven_hydration.py` 创建制品，再使用 `--hydrated-maven-cache` 将目录传给工作区准备、离线检查及试验命令。配对控制器支持重复的 `--hydrated-maven-cache TASK=PATH`。准备和验证将缓存、Maven 设置及离线策略绑定到同一任务。

`polybench_trial.py` 准备工作区，执行指定适配器命令，限制日志及轨迹，使用可信宿主 Git 从固定基准提取候选补丁，拒绝任何 .git 控制元数据变更或验证用测试路径修改，再在新任务容器中独立验证。比较指纹绑定语料、任务、提示词、镜像、模型、服务、seed、Harness 版本、执行声明、允许环境变量名、适配器及运行时摘要、引擎版本、全部资源上限和宿主标识。补丁未解决或适配器失败是普通结果；引擎及清理失败是基础设施失败。`--model-executed` 只是操作者声明，还需完整请求/响应事件及非零已报告输入输出用量，不是模型服务的加密回执。条件不全时 `modelResults=0`。

`deepseek_pair.py run-polybench` 在此基础上执行独立最小 shell 与 Product App Protocol 两组。双方使用同一任务、OCI 命令环境和新容器验证器。比较输入排除六个组特有标识：`harness`、`harnessRevision`、`variant`、`adapterCommandTemplateSha256`、`adapterProgramSha256`、`adapterInputsSha256`，单变量实验另按声明规范化组名；推理强度实验还规范化对应服务指纹。其余执行条件须产生相同摘要。两次试验都必须结算、匹配预期模型配置、报告非零输入输出用量并满足 `modelResults=1`。聚合保留每个任务的试验摘要。该公开语料只用于开发，不替代私有留出集。

计划、配对及单 Product 筛选支持 `--cpus`、`--memory`、`--pids`，默认分别为 `4`、`12g`、`2048`。按实际引擎资源设置，例如 4 GiB 开发环境可指定 `--cpus 2 --memory 2g --pids 256`，离线准备检查也用相同限制。双方使用同一资源配置，实际回执必须一致，聚合和推广标识均保留它。较小资源限制不会放宽测试或超时条件，不得与不同配置结果混用。

试验通过 `LONGO_COMMAND_CONTAINER_CPUS`、`LONGO_COMMAND_CONTAINER_MEMORY`、`LONGO_COMMAND_CONTAINER_PIDS` 传给两组自带适配器。执行器据此构造 OCI 参数，在工作负载不可写的 `agent-artifacts/execution-control/oci-resource-profile.json` 原子保存最新已确认资源回执。验证及配对聚合检查双方回执；外部适配器也需实现此契约。

```bash
python3 evals/code/deepseek_pair.py plan-polybench \
  --materialized <materialized-corpus> \
  --task <instance-id> \
  --provider-fingerprint <provider-revision> \
  --toolchain-fingerprint <toolchain-revision> \
  --baseline-revision <baseline-revision> \
  --candidate-revision <candidate-revision>

python3 evals/code/deepseek_pair.py run-polybench \
  --materialized <materialized-corpus> \
  --task <instance-id> \
  --runtime </absolute/path/to/docker-or-podman> \
  --credential-file </absolute/path/to/deepseek.key> \
  --offline-evidence </absolute/path/to/task/offline-envelope.json> \
  --output <new-evidence-directory> \
  --provider-fingerprint <provider-revision> \
  --toolchain-fingerprint <toolchain-revision> \
  --baseline-revision <baseline-revision> \
  --candidate-revision <candidate-revision>
```

本地付费试验优先使用 `--credential-file`，避免在交互 shell 中导出密钥。文件必须属于当前用户、不是符号链接、无组或其他用户权限（例如 `chmod 600`），只含一行 UTF-8 密钥及可选末尾换行。全部离线检查通过后才读取，不将密钥或路径写入计划和结果，只传给明确允许的模型调用子进程。CI 仍支持 `DEEPSEEK_API_KEY`。

macOS 上也可从已有 Keychain 条目直接通过管道传入，不创建明文临时文件：

```bash
security find-generic-password -w -s longo-deepseek |
  python3 evals/code/deepseek_pair.py run-polybench ... --credential-stdin
```

`--credential-stdin` 只接受非交互、有大小限制的一行 UTF-8，与环境变量及文件选项互斥。凭据只在离线准入后读取，不进入 argv、公开计划或保留结果。

每个选中任务提供原始 `--offline-evidence` 文件。读取凭据、构建适配器或调用模型之前，重新检查任务和镜像、运行时标识、准备结果、离线 Maven 策略、Surefire 结果及容器清理。每道题的基线验证和可选的参考补丁验证都必须使用付费计划指定的 CPU、内存和 PID 上限。计划任务集合与通过准入的集合完全一致，公开计划保存验证后的摘要。

不拉取镜像即可执行这些合成 OCI 及 Product 测试：

```bash
scripts/verify-harnessbench-evaluator.sh
scripts/verify-harnessbench-workspace.sh
scripts/verify-harnessbench-offline-envelope.sh
scripts/verify-harnessbench-product-probe-stage.sh
scripts/verify-harnessbench-trial.sh
```

`polybench_offline_envelope.py` 在付费试验前准备固定工作区与 Maven 缓存，在新验证容器内应用非模型标记补丁。准备和验证必须采用同一缓存策略，确认容器清理完成，完整保留 XML 证据并逐份核验摘要和重新解析。准入依据由 `contractEvidenceMode` 区分。

- `baseline-failing-tests` 要求每个预期测试均有结果、至少一个 F2P 仍失败、全部 P2P 通过且无构建失败。
- `baseline-compile-gap-plus-reference` 要求确认基线因编译失败而没有生成任何 XML 报告，并且参考补丁在同一固定缓存下构建成功，通过全部预期 F2P 和 P2P 测试。

探针始终记录 `modelResults=0`，不评估任务成功。

使用经过审查的 Docker/Podman 引擎独立验证真实候选补丁：

```bash
python3 evals/code/polybench_evaluator.py \
  --materialized <materialized-corpus> \
  --task <instance-id> \
  --patch <candidate.patch> \
  --runtime </absolute/path/to/docker-or-podman> \
  --output <new-result.json> \
  --pull
```

对准备好的实际工作区和缓存，检查 Product Host 的命令执行机制：

```bash
scripts/run-harnessbench-real-product-probe.sh \
  --runtime </absolute/path/to/docker-or-podman> \
  --image <task-specific-image@sha256> \
  --platform linux/amd64 \
  --workspace <prepared-workspace> \
  --artifacts <artifact-root-containing-execution-home> \
  --base-commit <frozen-base-commit> \
  --maven-settings-sha256 <frozen-settings-sha256> \
  --output <new-product-command-result.json>
```

`RealOciProductProbeIT` 需显式启用。它通过 Product Host 和 Local Runtime，在工作区及命令制品的临时副本中执行读取命令，检查 `ANSWERED / code.answered`、原始源码不变及所属容器清理。报告绑定任务、引擎和镜像，记录 `taskSuccessEvaluated=false`。
