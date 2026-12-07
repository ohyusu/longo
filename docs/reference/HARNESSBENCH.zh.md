# Longo Code HarnessBench v1 契约

[English](HARNESSBENCH.md) | 简体中文

> 状态：Developer Preview 评测契约。真实模型表现由候选版本、完整任务集和可复核的原始结果证明。
>
> 范围：`evals/code` 下的离线、模型中立、严格配对 Coding Harness 评测。
> 非目标：生产 Runtime、数据库、Session Store、模型路由、OS sandbox 或公开排行榜。

## 1. 目标

Code Runtime、App Server 与首方 TUI 已形成可用的产品机制，但 RepoMap、JDT、Skills、AGENTS、
compaction、Reviewer 或 specialist explorer 是否值得进入默认路径，不能由功能清单决定。
HarnessBench 给每个新增认知能力一个共同零假设：

```text
same source + same prompt + same model/provider + same seed/budget/environment

minimal baseline
vs
one isolated candidate change
```

只有开发集与 held-out 集都产生稳定净收益，能力才有资格晋升默认 Harness。

## 2. 边界

HarnessBench 是仓库内独立文件工具，没有数据库和常驻服务。每次 Run 只在调用者指定、此前不存在的
输出目录中写入 workspace、scratch、bounded logs、trajectory 和 `result.json`；已有目录一律拒绝覆盖。
它不能修改 Runtime outcome，也不把评测记录写入产品 Session。

adapter 是独立进程：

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

## 3. 冻结任务

manifest v1 对每个任务固定：

- task id/type/language/build system；
- fixture/source revision 与 canonical tree SHA-256；
- prompt 文件的逐字节内容；
- wall-clock、captured output、trajectory 上限；
- exact-argv verification commands；
- required、allowed、forbidden changed paths；
- synthetic/upstream 来源、训练污染风险与 benchmark eligibility。

fixture digest 不一致、重复 JSON key、未知字段、逃逸相对路径、缺失 prompt 或非法预算都会在执行前失败。
成功依据是行为验证与作用域事实，不是匹配参考 Patch。

真实开发语料另以 `polybench-java-development-v1.lock.json` 固定公开的 SWE-PolyBench Verified Java 子集：
30 个任务、6 个仓库、17 个 Bug Fix、8 个 Feature、5 个 Refactoring。整体 CSV 的 byte size/SHA-256、
评测器 commit、每个 base commit 和每个 linux/amd64 image digest 均锁定。materializer 只输出原始问题、
test patch、F2P/P2P 和 verifier 配置，主动丢弃参考实现 patch。公开任务训练污染风险高，只能用于
development 和 ablation，不能标成 held-out。

## 4. Adapter 与环境

`run` 不经过 shell。Runner 提供：

```text
HARNESSBENCH_RUN_ID
HARNESSBENCH_TASK_ID
HARNESSBENCH_WORKSPACE
HARNESSBENCH_PROMPT_FILE
HARNESSBENCH_TRAJECTORY_FILE
HARNESSBENCH_MODEL_ID
HARNESSBENCH_SEED
```

默认只继承 PATH、JAVA_HOME、locale 和必要 OS 变量；HOME/TMPDIR 指向本次输出目录。Provider secret 必须
逐个用 `--allow-env` 授权，结果只记录变量名，不记录值或可逆摘要。调用者还必须显式给出 harness
revision、execution/network profile 与 toolchain fingerprint，不能用默认“当前环境”掩盖差异。该收缩减少漂移与意外凭证暴露，
但 Harness adapter 与 verification process 默认仍是 Host 进程，不是 sandbox。产品现已提供
digest-pinned OCI `run_command` boundary 的实现与 synthetic 控制面测试；它只隔离 Agent 命令，不会自动
隔离通用 HarnessBench 的 Host verification。公开 PolyBench 任务另有独立 OCI verifier：它不使用 host bind
mount、不把 Provider 凭据传入容器，并在同一 digest-pinned `/testbed` 中执行测试与解析结果。任务 workspace
准备器现在从同一 task image 创建无网络、无 host mount 的临时容器，先核对 frozen base，再在可抛弃 overlay
上 `reset --hard` 消除 image build 遗留的 tracked drift，复核 clean tree 并有界复制真实 Git workspace；同时
把 `/root/.m2/repository` 导出到 workspace 外、带摘要且拒绝符号链接的 Product Host command HOME。固定 Dockerfile 的静态
复核显示：23/30 预期在 build 时产生 Maven cache，7/30 没有预热，8/30 会改动 tracked 文件；后两项已进入
corpus gate。无离线 repository 的任务现在 fail closed，而不是临时开网络。真实恶意仓库仍须在受控的
原生 Linux 或已有容器引擎环境补 uid/rootfs 与逃逸演练；synthetic argv 证明不能代替这些运行时事实，
VM 不是产品前置条件。

## 5. Trajectory v1

trajectory 是 adapter 观察事实，不是产品 Session。每行 strict JSON，`schemaVersion=1`，`sequence` 从 1
连续递增，`runId` 必须匹配。允许的闭合事件：

```text
run.started
model.request / model.response
tool.started / tool.finished
usage
manual.intervention
operation.unknown
run.completed / run.failed
```

默认上限：4 MiB 文件、256 KiB 单行、10,000 events。首项必须为 `run.started`，末项必须是一个 terminal
event。Runtime/App Protocol 的原始事件可由 adapter 映射，但 HarnessBench 不重新解释其 Effect 或 UNKNOWN。
第一方 App adapter 会把同一 Provider turn 的内容无关 Context Manifest 绑定到对应 `model.response`：只保留
SHA-256、来源身份、消息/Context/投影标记数量与 Tool 声明数，不保留 prompt、代码、Tool output 或 continuation。

发生 Tool Result 投影时，Product Host 按需暴露 `context_inspect`。它既可按 toolCallId 和 UTF-8 字节偏移分页读取
canonical 原文，也可提供一个有界精确字面 `query`，直接定位该 Tool result 中下一个命中并从命中位置读取；查询不使用
正则、不跨当前 Session，也不会把原文复制进 Context Manifest。

## 6. 成功和指标

`verifiedTaskSuccess=true` 要求同时满足：

1. adapter 正常启动、未超时且 exit 0；
2. 所有独立 verification command 正常启动、未超时且 exit 0；
3. required change 已发生，且没有 outside/forbidden path；
4. trajectory 大小、顺序、identity 和 terminal framing 全部有效；
5. trajectory 终态是 `run.completed`；`run.failed` 即使后续行为校验偶然通过也不能计为任务成功。

App adapter 只用 trim 后视图判断 prompt 是否为空，实际提交给 Runtime 的仍是 manifest 所指文件的完整
UTF-8 文本，不做 trim 或换行归一化；trajectory 同时保存该实际文本的 SHA-256，便于核对输入边界。

结果记录：

- verified success；
- wall-clock、process timeout/exit、bounded stdout/stderr digest；
- input/cached/output/reasoning token、十进制 cost，以及每一项是否完整上报；
- 仅在对应事实完整时派生 cache-hit rate、input/output/total token per solved task、cost per solved task；
- tool calls、known failures、UNKNOWN、人工介入；
- Context Manifest 覆盖率、不同 digest、来源集合、投影标记消息数和最后一次 manifest；
- 重启安全 Run evidence 中每个 Provider occurrence 的 run/turn/model、token/cache/reasoning、TTFT、完成耗时、
  termination、request shape、Context Manifest 与对应 Context projection receipt；默认最多保留最近 128 次，
  超限时显式记录 omitted 数量，且不保留 prompt/response 正文；
- changed files、增加/删除行与 tree digest；
- source/prompt/model/provider/seed/budget/execution/network 的 comparison fingerprint。

`compare` 只接受 fingerprint 完全配对的 baseline/candidate；缺任一侧即失败，避免把模型、任务或环境差异
伪装成 Harness 增益。

Tool Interface 实验可在每个 Run 同时声明 `experiment-id`、`experiment-variable` 与 `experiment-arm`。
variable 只允许 `edit-dialect`、`read-representation`、`search-representation`、`tool-disclosure`、
`context-projection` 或 `compaction`；paired comparison 要求实验 ID/variable 相同、arm 不同，并继续要求全部
任务与环境 fingerprint 一致。这不能从代码层证明实现只改了一个变量，但会把实验意图写入结果并拒绝
混合 arm；review 仍必须核对 Harness revision 的实际 diff。

## 7. 验证范围与准入条件

`scripts/verify-harnessbench.sh` 当前证明：

- strict manifest 与 fixture digest；
- 两个相同条件的结果可配对；
- Java 行为 verification 通过；
- source edit 可被记录；
- 即使行为测试通过，额外修改 test 仍因 outside/forbidden path 被拒绝；
- smoke 运行明确报告 `model_results=0`。

真实 App Protocol adapter 优先读取 task-final 的 Runtime 累计 token/cost；当 Runtime 事件投影完整时，累计
input/output 必须与逐轮事件之和相等，否则 adapter 失败。Java Product Provider 边界会在 Provider 实际提供时
归一化 cached input 与 reasoning；缺失字段不会伪装成已上报的零。Harness 的 `usageComplete` 只在
input/cached-input/output/reasoning/cost
五项均上报时为真；App adapter 另记 `runtimeUsageComplete`，保留 Runtime 只针对 input/output/cost 的较窄
完整性事实。`compare` 同时输出 token、cost、各字段完整上报的 Run 数，以及严格按完整性门控的缓存命中率和
每个解决任务的效率指标；没有成功任务或证据不完整时输出 `null`，而不是无意义的零或无穷大。
通用 HarnessBench 与 DeepSeek PolyBench 聚合复用同一个 `efficiency_metrics.py`，Provider runner 只能提供
归一化事实，不能复制或改写效率口径。

成功率之外，trial 和 comparison 必须保留互不替代的完成事实。`productCompleted` 只来自合法终态
`run.completed`；PolyBench 的 `behaviorResolved` 只来自 fresh-container 独立 verifier 与路径策略。聚合分别输出
`productCompletedRuns`、`behaviorResolvedRuns` 和 `resolvedBehaviorWithoutProductCompletionRuns`。最后一项表示补丁行为
已由 verifier 解决、但产品 Run 没有正常完成；它仍计为任务失败，不能用正确补丁越过 Provider UNKNOWN、失败终态或
不完整 usage。保留这组正交事实是为了把下一次实验投向正确层级，而不是增加一个可调权重或宽松成功口径。

`evals/code/deepseek_pair.py` 提供 DeepSeek 同模型配对入口。Candidate 通过第一方 App Protocol 运行，并在 `initialize` 后核对 Java Product Host 的 provider、model 与 reasoning profile。结果绑定任务集合、模型和执行配置、两侧 Harness 身份及用量。UNKNOWN、人工介入、任务回归、用量不完整或 development / held-out 配置不一致都会阻止准入。

Maven 预构建剥离 Provider 凭据，实际 adapter 只接收明确允许的环境变量。`scripts/verify-deepseek-pair.sh` 使用合成样本验证这些规则，不发起模型调用；它的通过结果属于控制逻辑验证。
默认 Harness 准入还必须通过 provider-neutral 的每解决任务效率门禁。只要 Minimal Baseline 在该集合中至少
解决一个任务，Candidate 的 `inputTokensPerSolved`、`totalTokensPerSolved` 和 `toolCallsPerSolved` 都不得回退；
缺失、非有限或无法复核的指标按未通过处理，不用任意“允许放大倍数”掩盖成本。如果 Baseline 在完整集合中零
成功，则这些比率没有可定义分母，Candidate 可以凭真实 verified success 继续质量准入，但仍须满足完整 usage、
零任务回归、零 UNKNOWN、零人工介入以及 development + private held-out 的样本门槛。该规则只控制默认晋升，
不删除高质量但高成本的显式实验臂。

真实模型结果应保存在调用者指定的输出目录中，并与对应源码和制品版本一起核对。一次运行、单个任务的改进或开发集上的成功，均不足以形成默认策略的发布依据。仓库中的合成样本用于验证拒绝条件和统计口径，不代表模型效果。
Coding、成本和因果/故障门禁的统一机器入口见 [Evaluation Baseline](EVALUATION_BASELINE.zh.md)。它只编排本文件和
Reliability manifest 已有的权威 oracle，不建立平行评分逻辑。

改变上下文投影、请求形状、并发或最终结果策略时，应分别建立对照实验，固定其余任务、模型、预算和环境条件。保留全部失败与未知结果，并检查实验机制是否实际触发；执行顺序、缓存状态和轨迹差异必须进入结果解释。
当 PolyBench trial 注入完整 OCI command 配置时，Minimal Baseline 由独立的
`minimal_oci_shell.ts` 使用与 Product 相同的冻结机械信封：digest image、明确 Linux platform、`/testbed`、
network none、read-only root、drop-all capabilities、资源上界、三个受控 writable mount、Provider 凭据隔离、
cidfile 创建证明和显式 `rm --force` 清理证明。它没有复用 Java CodeWorkspace 或 Product Tool 语义，避免把
Candidate 的 Harness 实现带入 Baseline；同时也避免把 Host 与 OCI 环境差异错算成 Harness 收益。

`deepseek_pair.py plan-polybench/run-polybench` 现已把这条独立 Baseline 与 `polybench_trial.py` 正式接通。
每个任务的两侧都从同一个 materialized contract、digest image、`linux/amd64`、`/testbed`、network-none、
CPU/memory/PID 与 fresh-container verifier 出发；聚合前删除且只删除 harness revision、variant 与 adapter
program/template digest 五个实验臂字段，其余 comparisonInput 必须产生相同归一化摘要。两侧还必须各自
`modelResults=1`、模型 profile 精确一致、input/output usage 非零且已上报、trial settled，任一基础设施失败
都会让整组证据失败。结果为每个 task 保留 baseline/candidate trial SHA-256，而不会把单纯的 Host/OCI 差异
计成 Harness 收益。

公开 PolyBench 仍严格只属于 development；它的 metadata 明确 `benchmarkEligible=false`，不能冒充 held-out。
私有 held-out 继续通过经过 review 的 HarnessBench manifest 进入最终 `adjudicate`，仓库当前不包含其任务或
真实模型结果。因此控制面 CI 仍诚实报告 `model-results=0`，直到操作者提供凭据、已物化 development 语料、
可审核的私有 held-out 与真实 OCI engine 后分别生成并保留原始证据。

正式 `run --purpose held-out` 现在还必须显式提供 `--development-evidence <pair-result.json>`。控制器会在读取
Provider credential 之前重验其内嵌摘要，要求至少 5 个 development 任务通过对应的成功率、效率、UNKNOWN 与
人工介入门槛，并要求 held-out 计划与 development 证据的模型及两侧冻结 Harness 身份完全一致；失败、样本不足
或候选漂移都会 fail closed。最终 `adjudicate` 再重复候选身份核对。这样 private held-out 只用于确认已经冻结且
在 development 成立的候选，不再为当前已知失败的方向继续消耗题目保密预算和 Provider token。

默认策略准入还要求证明两侧实际采用的累计 Run 预算可比。单次输出上限相同，不代表模型轮次、累计 token、工具调用、输入字符和输出字符预算相同。累计预算未获证明时，观测质量指标仍保存在 `observedQualityPassed`，但 `budgetComparability.status=UNVERIFIED`、最终 `passed=false`。自填 `VERIFIED` 或使用相同产品名称不能解除该检查。
正式 development 运行入口为：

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

CLI 的默认配置为 `deepseek-flash / high / 131072 / polybench-unattended`；示例显式固定这些值，
每个选中任务还必须提供对应的 `--offline-evidence`，有多个任务时重复该参数。`--max-output-tokens` 是每次模型
请求的输出上限，不是整组试验的总 token 或费用预算；它进入两臂的模型 profile 与 Provider fingerprint，并通过
`LONGO_MAX_OUTPUT_TOKENS` 传入实际请求。环境中已设的值若与 CLI 不一致，Runner 会拒绝运行。
两侧试验应使用相同的单次上限。通过 `--credential-file` 提供凭据时，它必须是当前用户拥有、非符号链接、没有 group/world 权限（例如 `chmod 600`）的普通文件，
内容为一行 UTF-8 key，可带一个末尾换行。Runner 先完成全部 offline-envelope 重验，再读取密钥；密钥和文件路径
均不进入 plan/result evidence，只允许显式 Provider 子进程继承。CI 仍可使用 `DEEPSEEK_API_KEY`；Maven Product
预构建继续使用剥离 Provider 凭据的环境。macOS Keychain 等非交互式秘密来源也可通过
`--credential-stdin` 匿名 pipe 输入一行 bounded UTF-8 key；它不接受终端交互输入，不创建临时明文文件，且与
环境变量、`--credential-file` 三者严格互斥。示例：

```bash
security find-generic-password -w -s longo-deepseek |
  python3 evals/code/deepseek_pair.py run-polybench ... --credential-stdin
```

`scripts/verify-harnessbench-external-corpus.sh` 进一步从固定 SHA-256 的官方数据源复核并物化 30 个
真实 Java 任务，证明 selection record、base commit、测试材料、评测器 commit 和 30 个容器 image digest
没有漂移，且输出不含参考实现。它还从同一冻结 Dockerfile 复核 23 个 cache-expected、7 个需要独立离线
cache setup、8 个预期存在 build-time tracked drift 的任务事实。该门禁仍不拉取大型镜像、不运行 Agent，
这些只是静态准备条件，所以继续报告 `model_results=0`。

`evals/code/polybench_evaluator.py` 已独立实现冻结任务的 OCI 成功判定：只接受任务对应的 GHCR
`image@sha256` 和 `linux/amd64`，拒绝可变 tag；容器无网络、无 host mount、drop-all capabilities、
no-new-privileges、无 Provider 凭据并有 CPU/memory/PID 上界。它先 check/apply test patch，再 check/apply
candidate patch，在 `/testbed` 执行固定命令并有界解析 Surefire XML；只有全部 F2P 通过且没有 P2P 失败才
记为 resolved。候选 patch 不可应用或测试未解是 settled result，engine/verifier 故障才是 infrastructure
failure。固定上游 scorer 本身不把 test process exit code 纳入 resolved；本地因此保留 exit evidence 但不
暗改这一条件，同时额外要求 XML 完整/可解析且无明确 build failure，差异须通过真实 cross-run 裁决。任务
overlay 因构建产物和 image cache 需要而保持可写，但没有 host mount；所有路径必须收到
`rm --force --volumes` 成功回执，否则不得 settle。
每个结果同时记录 materialized metadata、selected-record set 与单任务 contract 的 SHA-256；外部语料门禁
会让 30 个物化 contract 全部通过同一个 strict evaluator parser，并让 30 份真实 test patch 通过 trial 的
hidden-test path parser，避免生成侧、candidate scope policy 与执行侧独立漂移。

`scripts/verify-harnessbench-evaluator.sh` 用 synthetic Docker surface 证明上述 argv、顺序、exact test-set、
密钥隔离、普通未解/候选 patch 拒绝分类、可变镜像拒绝、禁止覆盖证据文件和删除证明。它不拉取或运行真实
image，因此同样明确 `model_results=0`。

`evals/code/polybench_workspace.py` 与 `scripts/verify-harnessbench-workspace.sh` 已实现并证明 Agent 输入侧：
task-specific digest image、`linux/amd64`、无网络/host mount/Provider secret、drop-all capability、
no-new-privileges 与资源上界。准备容器只为把 build-time drift 重置到 frozen HEAD 而保留可写、可抛弃的
overlay，不挂宿主目录；随后复核 clean tracked tree、有界复制 workspace，并有界复制/摘要 Maven repository
到 workspace 外的 command HOME。任一 cache 缺失、越界、含符号链接或容器删除未确认都不得 settle。输出只记录准备
事实，不判定任务成功，固定 `modelResults=0`。

`evals/code/polybench_trial.py` 把准备、Agent adapter、候选 patch 提取与 fresh-container 独立验证连成一次试验。
它先逐字节复核 `.git` 元数据未被 Agent 改写，再用 workspace 外、禁用全局/系统配置并显式固定 git-dir/
work-tree 的受信任 Git 对 frozen HEAD 提取 tracked/untracked patch，拒绝候选触碰 verifier test-patch 路径；
comparison fingerprint 同时绑定 corpus/task/prompt/image、model/provider/seed、harness revision、模型执行
声明、允许的环境变量名、adapter/runtime digest、结构化 OCI engine-version identity、准备后的 command HOME
digest、全部时间/CPU/memory/PID 预算和 Host identity。adapter 失败、
空 patch、测试未解仍是 settled ordinary result，engine/cleanup failure 才是 infrastructure failure。
`--model-executed` 只是操作者声明，并须同时存在数量闭合的 adapter request/response 事件及非零、已上报的
input/output usage；它仍不是 Provider 的密码学回执。任一事实缺失时，即使 synthetic adapter 伪造
`model.response` 或操作者传入声明，也固定 `modelResults=0`。

`scripts/verify-harnessbench-trial.sh` 已在 CI 证明完整 model-free 闭环：从真实临时 Git base 准备 workspace，
Product command path 固定为 `/testbed`，Product Host 使用准备器导出的 Maven cache HOME，提取的 Main patch
可在 fresh checkout 应用，独立 verifier resolved；
修改 Test.java、篡改 `.git/config`、仅声明模型但无 usage、空 patch、adapter exit 7、非法资源参数分别被
准确分类；另以 `podman` symlink→`podman-remote` 完成整条试验，证明严格入口保留已审核 client basename，
同时对真实解析文件做摘要。Provider secret 不进入 OCI 控制或持久证据，最终仍为 0 项模型成绩。

Code/Product Host 的 OCI 命令边界把镜像、平台和资源策略纳入命令摘要，凭据保留在宿主，容器通过宿主控制目录中的 ID 文件确认归属。命令结束后必须确认容器清理完成。实际平台验证应同时检查镜像缓存、Git 工作区、宿主身份和子进程退出，不能仅依据合成 argv 测试判断隔离效果。

## 8. 实际评测要求

开展真实评测前，需要：

1. 用当前工具版本重新核验任务、镜像、准备后的工作区和离线依赖，保留所有输入摘要。
2. 证明基线确实未解决目标行为、参考验证本身有效，并固定测试与候选变更范围。
3. 固定完整试验集合、两侧配置和执行顺序，保留全部尝试及成本，避免事后选择成功样本。
4. 在 development 通过后使用独立保留集核验；公开任务不能充当私有 held-out。
5. 将真实模型效果、控制逻辑测试、容器平台验证和协议一致性分别报告。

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

其中 offline-envelope gate 在任何模型费用之前，用固定无语义 marker patch 串联 preparation 与 fresh
verifier。只有两侧 frozen Maven settings digest/policy 一致、XML 完整可解析、预期测试全部被观察、
每份有界 XML 原文和摘要均被保留且由准入器重新解析、基线至少一个 F2P 仍失败、P2P 全通过且清理 settle，任务才可
进入模型试验；它不判定任务成功并固定 `modelResults=0`。

对已准备好的真实 workspace/cache，显式运行 Product Host OCI probe：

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

该 runner 不安装、创建或管理 VM。OCI 执行需要调用方提供 Docker/Podman；推荐在原生 Linux 或已有
容器环境运行。macOS 引擎内部是否采用虚拟化属于引擎实现选择，不是 Longo 的安装依赖。
runner 会把 workspace/artifacts 复制到一次性目录运行，并在出证前逐文件复核源目录未变。证据包随后可在
无容器引擎、无 VM 的机器上用 `polybench_offline_admission.py` 完整复核和聚合。

底层入口：

```bash
python3 evals/code/harnessbench.py validate --manifest <manifest>
python3 evals/code/harnessbench.py run ... --adapter-argv '["executable","arg"]'
python3 evals/code/harnessbench.py compare --baseline <dir> --candidate <dir>
```

单变量 Tool Interface Run 另传：

```bash
--experiment-id <stable-id> \
--experiment-variable <edit-dialect|read-representation|search-representation|tool-disclosure|context-projection|compaction> \
--experiment-arm <arm-id>
```
