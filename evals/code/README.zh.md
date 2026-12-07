# Longo Code HarnessBench

[English](README.md) | 简体中文

HarnessBench 在冻结的 workspace 上运行编码任务，捕获 adapter 的 trajectory 与变更，再执行独立 verifier。仓库中的 `smoke-v1` 使用确定性 adapter 测试此流程。使用 Python 3.10+ 和 JDK，从仓库根目录运行：

```bash
scripts/verify-harnessbench.sh
```

development 和 held-out 任务使用不可变 revision 或已审查的源码归档。验证行为并记录来源和污染风险。配对报告绑定任务、精确 UTF-8 prompt、模型、provider、seed、预算、执行 profile、网络策略及工具链。每份结果还记录其 harness revision，两臂可以不同。

runner 原样传递 prompt bytes，不做 trim 或归一化。任务成功要求 `run.completed` 终态事件和独立 verifier 通过。

普通 `run` 的 `workspace/` 保留 adapter 提交。runner 在 adapter 退出时捕获 diff 和 trajectory。验证命令在 `verification/workspace/` 中运行，使用 trajectory 的副本。comparison fingerprint 绑定快照阶段。

## 比较轨道与任务验收

生成报告时选择 comparison track。

```bash
python3 evals/code/harnessbench.py compare \
  --baseline /absolute/baseline --candidate /absolute/candidate \
  --track same-model --output /absolute/new-same-model-report.json

python3 evals/code/harnessbench.py compare \
  --baseline /absolute/baseline --candidate /absolute/candidate \
  --track recommended-config --output /absolute/new-system-report.json
```

| 轨道 | 允许的配置差异 | 含义 |
| --- | --- | --- |
| `same-model`（默认） | Harness implementation/revision/variant | 在任务、精确 prompt、model/Provider fingerprint 和资源条件相同的情况下比较 Harness 行为。 |
| `recommended-config` | Harness 配置加 `modelId` 和 `providerFingerprint` | 在相同任务与资源条件下比较两套完整系统配置；模型/Provider 的贡献不能归因于 Harness。 |

`recommended-config` 轨道记录两套配置及其原始 fingerprint。其余所有 comparison input 均须匹配，包括任务、fixture、prompt、seed、预算、执行 profile、网络策略、工具链和 host。每臂须为每个 task 和 trial 提供一套配置。运行前冻结配置来源及 revision、adapter argv、试验日程与 verifier。该轨道拒绝单变量实验 metadata。

`unverifiedCompletions` 明确区分 Runtime 完成与独立验收的任务成功。它将已完成但未验证的 Run 分为：

- `verificationFailed`：每条独立验证命令均有明确的正常进程结算事实，至少一条退出码非零，且保留的验证结论与之相符。这是已观察到的验证失败；单个非零退出码不能确定业务缺陷或原因。
- `verificationUnknown`：缺失验证、没有命令、启动失败、超时、信号终止、进程事实无效/不一致，或无法取得验证结论。证据缺失不等于任务已被证伪。
- `verificationPassed`：独立命令通过，但另一准入条件（例如 adapter、trajectory 或 path policy）阻止任务成功。

所有保留的尝试都计入 token、调用、时间及费用总量。缺少价格使每解决任务成本未知。比较拒绝任一臂缺失的 trial。保留冻结日程及全部原始结果，以便检测两臂同时漏掉的试验。

`scripts/verify-harnessbench.sh` 覆盖完成分类、配对比较和作用域检查。其 `harnessbench_input_guard_test.py` suite 运行两个 synthetic adapter，并对照锁定输入及捕获文件检查结果。Durable WRITE 和 Session recovery 另有 `scripts/verify-adversarial-reliability.sh` 门禁。

对实现型 trial，在 App Protocol adapter argv 中添加 `--require-workspace-change`，要求该 Run 产生 workspace 变更。adapter 将选择记录到起始 trajectory event 并随 `run/start` 发送。与其他 comparison input 一同冻结此选项。只读及通用任务可以使用现有调用。是否解决问题仍由任务的独立 verifier 决定。

## Provider 配对控制器

`deepseek_pair.py` 规划、运行和评估 DeepSeek 配对试验。默认 `deepseek-flash`，使用 `--model` 选择 `deepseek-v4-flash` 或 `deepseek-v4-pro`。固定请求上限的 metered trial 要求 `deepseek-flash`。每个 Candidate 都须绑定 Product Host 的实际 provider、model 和 reasoning profile。任务 ID 必须是单个路径组成部分。

规划、执行和裁决使用 Python 3.10+。设置 `PYTHON` 选择 shell gate 的解释器。

```bash
PYTHON=python3.12 scripts/verify-deepseek-pair.sh
python3.12 evals/code/deepseek_pair.py plan --help
python3.12 evals/code/deepseek_pair.py run --help
python3.12 evals/code/deepseek_pair.py seal-held-out --help
python3.12 evals/code/deepseek_pair.py adjudicate --help
python3.12 evals/code/deepseek_pair.py adjudicate-ablation --help
```

held-out 运行要求 `--development-evidence` 指向摘要有效的 development `pair-result.json`，以及位于本仓库外的 `--held-out-attestation`。development 证据至少覆盖五个任务，通过适用的质量和效率门禁，并绑定相同 model 及两侧 harness identity。adjudicator 重新核验候选 identity。

独立 corpus owner 在执行前封存选中的 manifest、精确 prompt 和 repository/verifier fixture。manifest 和 attestation 都必须留在本仓库外。对 shard 重复传入 `--task`，或省略它以封存全部任务。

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

签发者确认私有来源、候选未见过该 corpus，以及 verifier 已在执行前封存。命令通过 digest 绑定选中 artifacts，新建 mode-`0600` 的 attestation 并拒绝覆盖。在选定输出目录保留完整 trial 日程、trajectory 和 verifier 结果。

对 PolyBench，minimal-shell 与 Product adapter 使用相同冻结 OCI image、platform、workspace、资源上限和清理要求。

可选 interface 实验声明稳定的 experiment id、恰好一个枚举变量及一个 arm。比较拒绝混合 experiment id/variable 或相同 arm，同时严格配对任务、模型、预算和环境。DeepSeek Product ablation controller 当前支持 context projection、request shape、READ batch scheduling、verification guidance 和 reasoning effort。通用 HarnessBench manifest 还保留 edit dialect、read/search representation、tool disclosure 和 compaction identity。

adapter 是独立进程。runner 通过 `HARNESSBENCH_*` 传递任务事实，提供独立 HOME，转发最小环境及 `--allow-env` 允许的变量名。每个 adapter 写入 v1 JSONL trajectory，sequence 连续。通用 smoke verifier 在 host 上运行。PolyBench 任务命令与验证在任务 digest-pinned OCI image 的 `/testbed` 中执行。

## 用量与耗时

每个 `provider/usage` event 描述一次原始逻辑调用，包括辅助调用与失败调用。input、cached-input、output、reasoning token 和十进制费用具有独立上报标记。App Protocol adapter 消费累计终态 usage，事件投影完整时拒绝重复调用或不一致的总量。费用来自 terminal usage 与独立 provider meter。

`logicalModelCalls` 统计进入 `model.generate` 的次数，包括失败和 summary 调用。逻辑调用内部的物理 retry 不增加逻辑调用次数。没有权威计数时指标保持未上报，不产生 per-solve 比率。HarnessBench `usageComplete` 要求五个维度全部上报；`runtimeUsageComplete` 保留 Runtime 较窄的 input/output/cost 声明。

`efficiency_metrics.py` 计算缓存命中率、每解决任务的 input/output/total token、费用、tool 和 model call 次数、agent 毫秒数，以及每小时解决任务数。失败尝试仍计入分子。缺少必需输入或 verified solve 数为零时，相应比率为 `null`。`toolCallsByName` 之和必须等于总 tool call 数。

第一方 adapter 的 agent time 在 Runtime 终态停止计时，早于 teardown、restart/resume 检查与 hidden grading。没有计时的 adapter 报告明确标记的进程耗时 fallback。端到端耗时单独记录。

`contentFreeToolInputReuse` 统计一个 Run 内重复的精确 tool input，包括成功后重复的输入。每个 adapter 用新生成且不记录的 HMAC key 保护输入摘要，记录 Run 内 fingerprint、输入种类及字符数。字段缺失使此诊断标记为不完整。

minimal/Product development 门禁检查每 verified solve 的 wall time 和 token。两臂价格都完整时，还要求 cost-per-solve 不回退。部分或不对称定价不通过准入。Product ablation 另检查 model call、agent time 和实验特定改善条件。

usage attribution 报告首次成功 workspace edit 前、该 edit 与 Java 准入验证之间、以及验证后的 response/input/output 总量。Product adapter 将 opaque `toolCallId` 与当前 terminal verification evidence 关联。边界缺失时对应 phase 不可用。指标保存计数与身份，不保存 prompt、command text 或 tool 内容。

第一方 trajectory 记录相对单调时钟。streaming baseline 拼接 SSE text、reasoning 和 indexed tool-call delta，请求最终 usage，并拒绝未闭合的 stream。DeepSeek cache usage 要求报告 hit/miss 数量，且两者之和等于 prompt token。

milestone 覆盖首次投影 model output、response completion、首次成功 mutation、已准入验证和 Runtime terminal。`firstModelOutputMs` 捕获 product surface 首次观察到的 assistant text delta、tool-call delta 或 reasoning-progress event。`firstModelResponseMs` 记录响应完成。付费第一方 trial 要求两臂均有首次输出和真实终态。验证耗时要求匹配 Java 已准入的 tool call。

匹配的 `toolCallId` 对产生任意 tool 活跃总时长、最大并发度、首 tool 时间及其余 non-tool 时间。重叠区间只计一次。ID 缺失或不匹配使 tool timing 不可用。minimal adapter 将外部 call ID 哈希后才记录到 trajectory。

Product Run 记录 Java 已结算 retry 次数、已准入 backoff、有界 failure code 和 provider 首事件/完成耗时 p95 观察。minimal baseline 报告零 retry。总 Run 时间及失败 Run 费用仍计入 per-solve 指标。

要寻找成功 edit 与已准入验证间的重复命令，筛查保留的 Product 结果：

```bash
python3 evals/code/harnessbench.py screen-verification-detour \
  --results <product-results-directory> \
  --minimum-distinct-tasks 2
```

筛查对每个不同 task 只计一次，并要求一次成功 edit、其后已准入验证及至少一条中间成功 command。不保留 command 或 model 内容。

缓存和成本测量使用 `--provider-meter`，通过两 adapter 共用的 loopback endpoint 转发 streaming response。记录聚合 usage、meter path latency、按 message role 和 tool definition 分类的 request byte 数。不保存 request/response content、header 或 content digest。

每个 task 和 arm 都有自己的 meter evidence。任务之间平衡 arm 顺序。cache/cost 准入至少要求两个任务，cached-input 与 cache-hit 总量一致，价格证据完整，transport attempts 已结算。提供该次 Run 适用的费率、币种、来源和时间表。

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

request-prefix stability 是独立 ablation；不要在一组付费 pair 中与 Tool-result projection 变量组合：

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

READ batch scheduling 同样是独立延迟实验。serial arm 禁用精确 read-only allow-list，使用一个 Tool permit；parallel arm 仅准入连续的 `read_file`、`read_files`、`list_files` 和 `search_files` 调用，同时保留 Provider 顺序提交和 WRITE barrier：

```bash
python3 evals/code/deepseek_pair.py plan \
  <required-corpus-and-profile-flags> \
  --pair-kind product-ablation \
  --experiment-id parallel-read-batch-v1 \
  --experiment-variable read-batch \
  --baseline-arm serial-v1 \
  --candidate-arm parallel-read-batch-v1
```

reasoning effort 是封闭的同 Product profile 实验，不是隐藏 retry policy。两臂固定模型、output budget、Product Harness、任务和 OCI envelope，只有精确 `high | max` profile 不同。public plan 记录 `reasoningEffortByArm`，两个 adapter 各自绑定预期 profile，并在 credential 准入前拒绝环境中的 reasoning override：

```bash
python3 evals/code/deepseek_pair.py plan-polybench \
  <required-corpus-and-profile-flags> \
  --pair-kind product-ablation \
  --experiment-id reasoning-high-vs-max-v1 \
  --experiment-variable reasoning-effort \
  --baseline-arm high \
  --candidate-arm max
```

reasoning-effort 准入要求更多 verified solve、无任务回退、完整 input/output usage、无 UNKNOWN 或人工介入，且每解决任务的 input token、total token 和 tool call 不回退。报告保留绝对耗时和费用差异。

聚合不相交、顺序平衡且 model、Product、experiment 和 corpus identity 匹配的 shard。aggregator 拒绝重复 task，核验每份原始 `trial.json` 和 trajectory 与 digest，并重新计算总量。完全相同的有序来源产生相同输出。

```bash
python3 evals/code/deepseek_pair.py aggregate-reasoning-polybench \
  --pair-result /absolute/path/to/shard-a/pair-result.json \
  --pair-result /absolute/path/to/shard-b/pair-result.json \
  --purpose development \
  --output /absolute/path/to/development-pair-result.json
```

每个新 shard 至少两个任务，使 seed 固定的 arm 顺序保持平衡。此命令只合并关闭 Provider meter 的 reasoning 实验；有定价的 prompt/cost 优化保留在原整体配对 Run。

若某任务模型证据不完整，在原始 run root 恢复完全验证的 arm，使 raw file 仍可迁移。

```bash
python3 evals/code/deepseek_pair.py recover-reasoning-polybench \
  --run-directory /absolute/path/to/paid-shard \
  --task <instance-id> \
  --purpose development \
  --output /absolute/path/to/paid-shard/recovered-observation.json
```

恢复出的严格子集保留原 cohort、排除的任务和 UNKNOWN 结果。它不能进入质量门禁、用于样本选择或晋级候选。恢复完整 cohort 才有资格进行普通质量检查。seed label 调度 arm 顺序并随各 source shard 保留。

`--candidate-first-fail-fast` 用于声明 seed 使 candidate 先执行的单任务 Product ablation。candidate 失败则写入 `screening-rejection.json`，在 baseline 前停止。candidate 成功则继续配对。PolyBench 裁决前要求已结算 Product terminal 和 fresh-container verifier 同时成立。

首次 provider call 前的 build/OCI 失败产生 infrastructure result。meter 保留每份证据摘要并报告 HarnessBench 与 provider 总量差异。其上游 HTTP/1.1 连接仅测量 metered path。native Java 延迟和吞吐应在未代理 provider path 上测量。

## PolyBench 开发任务

`corpus/polybench-java-development-v1.lock.json` 固定六个仓库的 30 个公开 Java development task。记录 dataset 和 selected-record hash、evaluator revision、base commit 和逐任务 GHCR image digest。`scripts/verify-harnessbench-external-corpus.sh` 获取固定 dataset，物化 prompt 和仅 verifier 使用的 test patch，丢弃 gold implementation patch。公开任务曝光使此 corpus 不适用于 held-out score。外部材料保留适用许可证及文件级声明。参见[评测工具与第三方许可证](../../SECURITY.zh.md#评测工具与第三方许可证)。

`polybench_evaluator.py` 是冻结 Java 任务成功合同的独立洁净实现。只接受任务专属 GHCR `image@sha256` 与 `linux/amd64`，创建无网络、无 host mount、无 Linux capability 和无 Provider credential 的 task container，先应用 test patch，再应用 candidate patch，在 `/testbed` 运行固定命令并有界解析 Surefire XML。成功要求每个声明的 fail-to-pass (F2P) 与 pass-to-pass (P2P) 测试都观察到 pass。
`testEvidence.failedFailToPass` 列出报告 failure/error 的 F2P。
`unobservedFailToPass` 列出没有 pass 或 failure 的 F2P，包括 skipped 和未选择测试。
`missingFailToPass` 保留所有仍需 pass 的 F2P 完整列表。patch 无法应用或普通测试失败是已结算未解决结果；engine/control 失败是 infrastructure failure。
root overlay 保持可写，因为 Maven/Gradle 产物与 image 预备 cache 需要写入。所有结束路径都要求 `rm --force --volumes` 的确认；缺少删除证据不得 settle。
每个结果还以 SHA-256 绑定 materialized metadata、selected-record set 和 task contract。external-corpus gate 将全部 30 个 materialized contract 交由同一 strict evaluator parser，并将每个真实 test patch 交由 trial 的 hidden-test path parser，使 corpus generation、candidate scope policy 和 execution 在 CI 中无法独立漂移。

`polybench_workspace.py` 验证冻结 `/testbed` base commit，在 disposable overlay 中重置 build-time tracked changes，要求 clean tracked tree，并限制 workspace copy。Product Host 将准备好的 tree 挂载到 `/testbed`。Provider credential 留在 host。

离线 Maven 准备使用 image cache 或经验证的 task-specific hydration artifact。如果 image 缺少所需依赖，使用 `polybench_maven_hydration.py` 创建 artifact。通过 `--hydrated-maven-cache` 将其目录传给 workspace、offline-envelope 和 trial 命令。paired controller 接受可重复的 `--hydrated-maven-cache TASK=PATH` 条目。preparer 和 verifier 将 cache、settings 和离线网络策略绑定至同一任务。

`polybench_trial.py` 闭合一次模型中立的产品 trial：准备 task-image workspace，以有界 logs 和 trajectory 运行 exact adapter argv，用可信 host Git executable 从冻结 Git base 提取 candidate patch，拒绝 `.git` control metadata 的任何 mutation 或 verifier test path 的编辑，并在 fresh task container 上调用独立 OCI evaluator。comparison fingerprint 绑定 corpus/task/prompt/image、model/provider/seed、harness revision、execution declaration、环境变量名、adapter/runtime digest、结构化 OCI engine-version identity、全部资源预算及 host identity。已结算未解决 patch 和 adapter failure 仍是普通结果；engine 或 cleanup 失败仍是 infrastructure failure。`--model-executed` 是显式 operator declaration，还要求配平的 adapter request/response event 与非零已上报 input/output usage；它仍不是 Provider 的密码学回执。若事实不全，即使 synthetic adapter 发出 `model.response`，`modelResults` 仍为零。

`deepseek_pair.py run-polybench` 是基于该 trial 的正式同模型 Product 比较。独立 minimal-shell baseline 与第一方 App Protocol Candidate 分别准备相同 materialized task、OCI command envelope 和 fresh-container verifier。配对前从各 trial comparison input 恰好移除六个 arm identity（`harness`、`harnessRevision`、`variant`、`adapterCommandTemplateSha256`、`adapterProgramSha256` 和 `adapterInputsSha256`），要求其他所有机械事实产生相同 hash。两个 trial 必须 settle、绑定精确 DeepSeek profile、报告非零 input/output usage 并保留 `modelResults=1`；聚合结果保留逐任务 trial digest。公开 PolyBench lock 仍仅供 development，明确不具备 benchmark eligibility，因此不能替代经审查的私有 held-out corpus。

PolyBench plan、paired run 和 single-Product screen 接受 `--cpus`、`--memory` 和 `--pids`（默认 `4`、`12g`、`2048`）。根据可用 OCI engine 显式设置，例如 4 GiB development VM 使用 `--cpus 2 --memory 2g --pids 256`，并对 offline readiness probe 使用相同上限。plan 冻结两臂共用的一个资源 envelope；trial receipt 必须匹配，aggregation/promotion identity 保留它。较小上限不放宽测试结论或 timeout 规则，不能与较大 envelope 的结果静默混用。

trial 通过 `LONGO_COMMAND_CONTAINER_CPUS`、`LONGO_COMMAND_CONTAINER_MEMORY` 和 `LONGO_COMMAND_CONTAINER_PIDS` 将相同上限转发给两个第一方 adapter。各 executor 根据该 profile 构造 OCI arguments，并在 workload 可写 mount 之外的 `agent-artifacts/execution-control/oci-resource-profile.json` 原子保留最新已确认的 container resource receipt。验证及配对聚合要求两臂 executor receipt 一致。外部 adapter 必须实现此 receipt 合同才能参与资源受限比较。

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

本地付费运行优先使用 `--credential-file`，而不是在交互 shell 中 export key。文件必须是当前用户拥有的 regular non-symlink file，无 group/world 权限（例如 `chmod 600`），包含恰好一行 UTF-8 key，可带一个末尾换行。runner 在每个 offline task envelope 重验后才读取它，绝不将 key 或文件路径放入 plan/result evidence，仅转发给显式 allow-list 的 Provider subprocess。`DEEPSEEK_API_KEY` 仍支持 CI。

macOS 上 owner 也可以直接 pipe 已有 Keychain item，不创建明文临时文件：

```bash
security find-generic-password -w -s longo-deepseek |
  python3 evals/code/deepseek_pair.py run-polybench ... --credential-stdin
```

`--credential-stdin` 仅接受非交互、有界的 UTF-8 行，与 `DEEPSEEK_API_KEY` 和 `--credential-file` 均互斥。credential 输入仍只发生在 offline admission 之后，永不进入 argv、public plan 或保留的 result evidence。

为每个选中任务提供一份原始 `--offline-evidence` 文件。`run-polybench` 在读取 credential、构建 adapter 或调用 provider 前，重新验证 task/image 和 runtime identity、preparation、离线 Maven policy、Surefire 测试结果及容器清理。planned 与 admitted task set 必须完全一致。public plan 记录已验证 digest。

不拉取 image 即可运行 synthetic OCI 和 Product gate：

```bash
scripts/verify-harnessbench-evaluator.sh
scripts/verify-harnessbench-workspace.sh
scripts/verify-harnessbench-offline-envelope.sh
scripts/verify-harnessbench-product-probe-stage.sh
scripts/verify-harnessbench-trial.sh
```

`polybench_offline_envelope.py` 是 model-cost 准入门禁。先准备冻结 workspace/cache，再在 fresh verifier 中应用固定非模型 marker patch。仅在 preparation 和 verifier 报告完全一致的 frozen-cache policy、XML 完整且保留逐报告 digest 并经独立重新解析、每个预期测试均被观察到、至少一个 F2P 仍失败从而证明 baseline 未解决、所有 P2P 通过、cleanup settle 且无 build failure 时准入任务。probe 永不评估任务成功，始终记录 `modelResults=0`。

只有具备经过审查的 Docker/Podman engine 后才评估真实 candidate：

```bash
python3 evals/code/polybench_evaluator.py \
  --materialized <materialized-corpus> \
  --task <instance-id> \
  --patch <candidate.patch> \
  --runtime </absolute/path/to/docker-or-podman> \
  --output <new-result.json> \
  --pull
```

针对已准备的真实 workspace/cache 运行 Product Host command boundary：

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

`RealOciProductProbeIT` 是 opt-in。它通过 Product Host 和 Local Runtime 在准备好的 workspace 与 command artifact 的 disposable copy 中运行事实读取命令。检查 `ANSWERED / code.answered`、原始 source 未变及 owned container 清理。结果绑定测试任务、engine 与 image，并记录 `taskSuccessEvaluated=false`。
