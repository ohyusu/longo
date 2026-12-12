# Longo Code HarnessBench

English | [简体中文](README.zh.md)

HarnessBench runs coding tasks against a frozen workspace, captures the adapter's trajectory and changes, and executes an independent verifier. The checked-in `smoke-v1` uses a deterministic adapter to test this workflow. Run it from the repository root with Python 3.10+ and a JDK.

```bash
scripts/verify-harnessbench.sh
```

Use immutable revisions or reviewed source archives for development and held-out tasks. Verify behavior and record the source and contamination risk. A paired report binds the task, exact UTF-8 prompt, model, provider, seed, budgets, execution profile, network policy and toolchain. Each result also records its harness revision, which may differ between arms.

The runner passes prompt bytes without trimming or normalization. Task success requires a `run.completed` terminal event and a passing independent verifier.

For an ordinary `run`, `workspace/` retains the adapter's submission. The runner captures the diff and trajectory when the adapter exits. Verification commands run in `verification/workspace/` with a copy of that trajectory. The comparison fingerprint binds the snapshot phase.

## Comparison tracks and task acceptance

Select the comparison track when generating a report.

```bash
python3 evals/code/harnessbench.py compare \
  --baseline /absolute/baseline --candidate /absolute/candidate \
  --track same-model --output /absolute/new-same-model-report.json

python3 evals/code/harnessbench.py compare \
  --baseline /absolute/baseline --candidate /absolute/candidate \
  --track recommended-config --output /absolute/new-system-report.json
```

| Track | Permitted configuration differences | Meaning |
| --- | --- | --- |
| `same-model` (default) | Harness implementation/revision/variant | Compare Harness behavior with identical task, exact prompt, model/Provider fingerprint and resource conditions. |
| `recommended-config` | Harness configuration plus `modelId` and `providerFingerprint` | Compare two complete system configurations under the same task and resource conditions; the model/Provider contribution cannot be attributed to the Harness. |

The `recommended-config` track records both configurations and their original fingerprints. All other comparison inputs must match, including the task, fixture, prompt, seed, budgets, execution profile, network policy, toolchain and host. Each arm must supply one configuration per task and trial. Freeze the configuration source and revision, adapter argv, trial schedule and verifier before running. This track rejects single-variable experiment metadata.

`unverifiedCompletions` makes the gap between a Runtime completion and independently accepted task
success visible. It partitions completed-but-unverified runs into:

- `verificationFailed`: every independent verification command settled with explicit normal process
  facts, at least one exited nonzero, and the retained verification verdict agrees. This is observed
  verification failure; a nonzero command alone does not identify a business defect or its cause.
- `verificationUnknown`: missing verification, no commands, start failure, timeout, signal termination,
  malformed/inconsistent process facts or an unavailable verdict. Missing evidence is not a refuted task.
- `verificationPassed`: independent commands passed, while another admission condition prevented task
  success, such as adapter, trajectory or path-policy failure.

All retained attempts contribute to the token, call, time and cost totals. A missing price makes cost per solve unknown. Comparison rejects trials missing from either arm. Retain the frozen schedule and all original results so omissions from both arms can be detected.

`scripts/verify-harnessbench.sh` covers completion classification, paired comparisons and scope checks. Its `harnessbench_input_guard_test.py` suite runs two synthetic adapters and checks their results against locked inputs and captured files. Durable WRITE and Session recovery have a separate gate in `scripts/verify-adversarial-reliability.sh`.

For an implementation trial, add `--require-workspace-change` to the App Protocol adapter argv to request a workspace change for that run. The adapter records the selection in the starting trajectory event and sends it with `run/start`. Freeze this option with the other comparison inputs. Read-only and general tasks can use the existing invocation. The task's independent verifier still determines whether the submitted code solves the problem.

## Provider paired controller

`deepseek_pair.py` plans, runs and evaluates paired DeepSeek trials. It defaults to `deepseek-flash`. Use `--model` to select `deepseek-v4-flash` or `deepseek-v4-pro`. Metered trials with fixed request limits require `deepseek-flash`. Each candidate must bind the Product Host's effective provider, model and reasoning profile. Task IDs must be single path components.

Use Python 3.10+ for planning, execution and adjudication. Set `PYTHON` to select the shell gate's interpreter.

```bash
PYTHON=python3.12 scripts/verify-deepseek-pair.sh
python3.12 evals/code/deepseek_pair.py plan --help
python3.12 evals/code/deepseek_pair.py run --help
python3.12 evals/code/deepseek_pair.py seal-held-out --help
python3.12 evals/code/deepseek_pair.py adjudicate --help
python3.12 evals/code/deepseek_pair.py adjudicate-ablation --help
```

A held-out run requires `--development-evidence` pointing to a digest-valid development `pair-result.json` and `--held-out-attestation` outside this repository. Development evidence must cover at least five tasks, pass the applicable quality-and-efficiency gate and bind the same model and both harness identities. The adjudicator rechecks candidate identity.

The independent corpus owner seals the selected manifest, exact prompts and repository/verifier fixtures before execution. Both the manifest and attestation must stay outside this repository. Repeat `--task` for a shard, or omit it to seal every task.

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

The issuer confirms the private source, that the candidate has not seen the corpus, and that the verifier was sealed before execution. The command binds the selected artifacts by digest, creates a new mode-`0600` attestation and refuses overwrite. Keep the full trial schedule, trajectories and verifier results in the selected output directory.

For PolyBench, both the minimal-shell and Product adapters use the same frozen OCI image, platform, workspace, resource limits and cleanup requirements.

Optional interface experiments declare a stable experiment id, exactly one enumerated variable and
one arm. Comparison rejects mixed experiment ids/variables or identical arms while keeping task,
model, budget and environment pairing strict. The DeepSeek Product ablation controller currently
supports context projection, request shape, READ batch scheduling, verification guidance and
reasoning effort. Generic HarnessBench manifests also retain edit dialect, read/search representation,
tool disclosure and compaction identities.

Adapters are independent processes. The runner passes task facts through `HARNESSBENCH_*`, provides a separate HOME and forwards a minimal environment plus names allowed by `--allow-env`. Each adapter writes a v1 JSONL trajectory with contiguous sequence numbers. The generic smoke verifier runs on the host. PolyBench task commands and verification run inside the task's digest-pinned OCI image at `/testbed`.

## Usage and timing

Each `provider/usage` event describes an original logical call, including auxiliary and failed calls. Input, cached-input, output and reasoning tokens and decimal cost have independent reporting flags. The App Protocol adapter consumes cumulative terminal usage and rejects duplicate calls or inconsistent totals when the event projection is complete. Cost comes from terminal usage and the independent provider meter.

`logicalModelCalls` counts entries into `model.generate`, including failed and summary calls. A physical retry inside a logical call adds no logical call. Without an authoritative count the metric remains unreported and produces no per-solve ratio. HarnessBench `usageComplete` requires all five dimensions. `runtimeUsageComplete` records the narrower Runtime input/output/cost claim.

`efficiency_metrics.py` computes cache hit percentage, input/output/total tokens per solve, cost per solve, tool and model calls per solve, agent milliseconds per solve and solves per hour. Failed attempts stay in the numerator. A missing required input or zero verified solves yields `null` for the affected ratio. `toolCallsByName` must sum to the total tool-call count.

For first-party adapters, agent time stops at the Runtime terminal before teardown, restart/resume checks and hidden grading. Unclocked adapters report a labelled process-duration fallback. End-to-end duration is recorded separately.

`contentFreeToolInputReuse` counts repeated exact tool inputs within a run, including repeats after success. Each adapter protects the input digest with a fresh, unrecorded HMAC key and records a run-local fingerprint, input kind and character count. Missing fields mark this diagnostic incomplete.

The minimal/Product development gate checks wall time and tokens per verified solve. Complete prices in both arms also require cost-per-solve non-regression. Partial or asymmetric pricing fails admission. Product ablations additionally check model calls, agent time and the experiment-specific improvement criteria.

Usage attribution reports response, input and output totals before the first successful workspace edit, between that edit and Java-admitted verification, and after verification. The Product adapter joins opaque `toolCallId` values to current terminal verification evidence. If a boundary is missing, the corresponding phase is unavailable. The metric stores counts and identities without prompts, command text or tool contents.

First-party trajectories record a relative monotonic clock. The streaming baseline assembles SSE text, reasoning and indexed tool-call deltas, requests final usage and rejects an unterminated stream. DeepSeek cache usage requires reported hit and miss counts that sum to prompt tokens.

Milestones cover first projected model output, response completion, first successful mutation, admitted verification and Runtime terminal. `firstModelOutputMs` captures the first assistant text delta, tool-call delta or reasoning-progress event as observed at the product surface. `firstModelResponseMs` records response completion. Paid first-party trials require first output and the actual terminal on both arms. Verification timing requires a matching Java-admitted tool call.

Matched `toolCallId` pairs yield total time with any tool active, maximum concurrency, first-tool time and remaining non-tool time. Overlapping intervals count once. Missing or unmatched IDs make tool timing unavailable. The minimal adapter hashes external call IDs before recording them in a trajectory.

Product runs record Java-settled retry counts, admitted backoff, bounded failure codes and provider first-event/completion p95 observations. The minimal baseline reports its zero retries. Total run time and failed-run cost remain included in per-solve metrics.

To find repeated commands between successful edits and admitted verification, screen retained Product results.

```bash
python3 evals/code/harnessbench.py screen-verification-detour \
  --results <product-results-directory> \
  --minimum-distinct-tasks 2
```

The screen counts each distinct task once and requires a successful edit, later admitted verification and at least one intervening successful command. It retains no command or model content.

For cache and cost measurements, `--provider-meter` forwards streamed responses through a loopback endpoint shared by both adapters. It records aggregate usage, meter-path latency and request byte counts by message role and tool definitions. It stores no request/response content, headers or content digests.

Each task and arm has its own meter evidence. Arm order is counterbalanced across tasks. Cache/cost admission requires at least two tasks, matching cached-input and cache-hit totals, complete price evidence and settled transport attempts. Supply the rates, currency, source and schedule applicable to the run.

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

Request-prefix stability is an independent ablation; do not combine it with the Tool-result projection variable
in one paid pair:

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

READ batch scheduling is likewise an independent latency experiment. The serial arm disables the
exact read-only allow-list and uses one Tool permit; the parallel arm admits only contiguous
`read_file`, `read_files`, `list_files` and `search_files` calls while retaining provider-order commit
and WRITE barriers:

```bash
python3 evals/code/deepseek_pair.py plan \
  <required-corpus-and-profile-flags> \
  --pair-kind product-ablation \
  --experiment-id parallel-read-batch-v1 \
  --experiment-variable read-batch \
  --baseline-arm serial-v1 \
  --candidate-arm parallel-read-batch-v1
```

Reasoning effort is a closed same-Product profile experiment rather than a hidden retry policy. Both
arms keep the model, output budget, Product Harness, task and OCI envelope fixed; only the exact
`high | max` profile differs. The public plan records `reasoningEffortByArm`, both adapters bind their
own expected profile, and an ambient reasoning override is rejected before credential admission:

```bash
python3 evals/code/deepseek_pair.py plan-polybench \
  <required-corpus-and-profile-flags> \
  --pair-kind product-ablation \
  --experiment-id reasoning-high-vs-max-v1 \
  --experiment-variable reasoning-effort \
  --baseline-arm high \
  --candidate-arm max
```

Reasoning-effort admission requires more verified solves, no task regression, complete input/output usage, no unknown outcomes or manual intervention, and non-regressing input tokens, total tokens and tool calls per solve. Reports retain the absolute duration and cost deltas.

Aggregate disjoint counterbalanced shards with matching model, Product, experiment and corpus identities. The aggregator rejects duplicate tasks, verifies each raw `trial.json` and trajectory against its digest, and recomputes the totals. Identical ordered sources reproduce the same output.

```bash
python3 evals/code/deepseek_pair.py aggregate-reasoning-polybench \
  --pair-result /absolute/path/to/shard-a/pair-result.json \
  --pair-result /absolute/path/to/shard-b/pair-result.json \
  --purpose development \
  --output /absolute/path/to/development-pair-result.json
```

Use at least two tasks per new shard so seed-fixed arm order remains counterbalanced. The command only
joins Provider-meter-disabled reasoning experiments; priced prompt/cost optimizations remain in their
original monolithic paired run.

If a task has incomplete model evidence, recover fully verified arms at the original run root so the raw files remain relocatable.

```bash
python3 evals/code/deepseek_pair.py recover-reasoning-polybench \
  --run-directory /absolute/path/to/paid-shard \
  --task <instance-id> \
  --purpose development \
  --output /absolute/path/to/paid-shard/recovered-observation.json
```

A recovered strict subset preserves the original cohort, excluded tasks and unknown outcomes. It cannot enter a quality gate, be used for sample selection or promote a candidate. A complete recovered cohort is eligible for the ordinary quality check. Seed labels schedule arm order and remain attached to each source shard.

`--candidate-first-fail-fast` is available for a one-task Product ablation whose declared seed places the candidate first. A failed candidate writes `screening-rejection.json` and stops before the baseline. A successful candidate continues the pair. PolyBench requires both a settled Product terminal and a fresh-container verifier before deciding.

A build or OCI failure before any provider call produces an infrastructure result. The meter retains each evidence digest and reports differences between HarnessBench and provider totals. Its upstream HTTP/1.1 connection measures only the metered path. Measure native Java latency and throughput on the unproxied provider path.

## PolyBench development tasks

`corpus/polybench-java-development-v1.lock.json` pins 30 public Java development tasks from six repositories. It records dataset and selected-record hashes, the evaluator revision, base commits and per-task GHCR image digests. `scripts/verify-harnessbench-external-corpus.sh` retrieves the pinned dataset and materializes prompts and verifier-only test patches. It discards gold implementation patches. Public task exposure makes this corpus unsuitable for a held-out score. External materials retain their applicable licenses and file-level notices. See [Evaluation tooling and third-party licenses](../../SECURITY.md#evaluation-tooling-and-third-party-licenses).

`polybench_evaluator.py` is an independent clean implementation of the frozen Java task success
contract. It accepts only the task-specific GHCR `image@sha256` on `linux/amd64`, creates the task
container without network access, host mounts, Linux capabilities or Provider credentials, applies
the test patch before the candidate patch, runs the frozen command in `/testbed`, and parses bounded
Surefire XML. Success requires an observed pass for every declared fail-to-pass (F2P) and pass-to-pass (P2P) test.
`testEvidence.failedFailToPass` lists F2P tests that reported a failure or error.
`unobservedFailToPass` lists F2P tests without a pass or failure, including skipped and unselected tests.
`missingFailToPass` retains the complete list of F2P tests that still require a pass. An inapplicable patch or
ordinary failing test is a settled unresolved result; engine/control failure is infrastructure failure.
The root overlay remains writable because Maven/Gradle output and image-prepared caches require it.
Every created evaluator container requires an acknowledged `rm --force --volumes` before settlement; missing deletion evidence cannot settle. This rule is specific to the isolated verifier, not the Product command backend. The latter uses the [execution reliability contract](../../docs/reference/EXECUTION_RELIABILITY.md) for exit receipts, non-force removal and exact-ID absence.
Each result also binds the materialized metadata, selected-record set and task contract by SHA-256.
The external-corpus gate loads all 30 materialized contracts through this same strict evaluator parser,
and loads every real test patch through the trial's hidden-test path parser, so corpus generation,
candidate scope policy and execution cannot drift independently in CI.

`polybench_workspace.py` verifies the frozen `/testbed` base commit, resets build-time tracked changes in the disposable overlay, requires a clean tracked tree and bounds the workspace copy. The Product Host mounts the prepared tree at `/testbed`. Provider credentials stay on the host.

Offline Maven preparation uses the image cache or a verified task-specific hydration artifact. If the image lacks the required dependencies, create an artifact with `polybench_maven_hydration.py`. Pass its directory with `--hydrated-maven-cache` to the workspace, offline-envelope and trial commands. The paired controller accepts repeatable `--hydrated-maven-cache TASK=PATH` entries. The preparer and verifier bind the cache, settings and offline network policy to the same task.

`polybench_trial.py` closes one model-neutral product trial: prepare the task-image workspace, run an
exact adapter argv with bounded logs and trajectory, extract the candidate patch from the frozen Git
base with a trusted host Git executable, reject any mutation of `.git` control metadata or edits to
verifier test paths, and invoke the independent
OCI evaluator on a fresh task container. Its comparison fingerprint binds corpus/task/prompt/image,
model/provider/seed, harness revision, execution declaration, environment names, adapter/runtime
digests, structured OCI engine-version identity, all resource budgets and host identity. Settled
unresolved patches and adapter failures remain
ordinary results; engine or cleanup failures remain infrastructure failures. `--model-executed` is an
explicit operator declaration that also requires balanced adapter request/response events plus nonzero,
reported input/output usage; it is still not a cryptographic Provider receipt. Without all of those
facts, `modelResults` remains zero even if a synthetic adapter emits `model.response`.

`deepseek_pair.py run-polybench` is the formal same-model Product comparison over that trial. It runs
the independent minimal-shell baseline and the first-party App Protocol Candidate through separate
preparations of the same materialized task, OCI command envelope and fresh-container verifier. Before
pairing it removes exactly the six arm identities (`harness`, `harnessRevision`, `variant`,
`adapterCommandTemplateSha256`, `adapterProgramSha256`, and `adapterInputsSha256`) from each trial
comparison input, normalizes the declared experiment arm and (for reasoning-effort experiments) the arm-specific provider fingerprint, and requires every remaining mechanical fact to hash identically. Both trials must settle, bind the exact DeepSeek profile, report nonzero input and
output usage and retain `modelResults=1`; per-task trial digests are retained in the aggregate result.
The public PolyBench lock remains development-only and explicitly benchmark-ineligible, so it cannot
substitute for a reviewed private held-out corpus.

PolyBench plans, paired runs and single-Product screens accept `--cpus`, `--memory` and `--pids`
(defaults: `4`, `12g`, `2048`). Set them explicitly for the available OCI engine, for example
`--cpus 2 --memory 2g --pids 256` on a 4 GiB development VM, and use the same limits for the
offline readiness probe. The plan freezes one resource envelope for both arms; trial receipts
must match it, and aggregation/promotion identities retain it. Smaller limits do not relax the
test verdict or timeout rules and must not be silently mixed with larger-envelope results.

The trial forwards the same limits through `LONGO_COMMAND_CONTAINER_CPUS`,
`LONGO_COMMAND_CONTAINER_MEMORY` and `LONGO_COMMAND_CONTAINER_PIDS`
to both first-party adapters. Each executor constructs its OCI arguments from that profile and
atomically retains the latest confirmed container resource receipt under
`agent-artifacts/execution-control/oci-resource-profile.json`, outside workload-writable mounts.
Verification and paired aggregation require matching executor receipts for both arms. External adapters must implement this receipt contract for resource-bounded comparisons.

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

For paid local runs, prefer `--credential-file` over exporting a key in an interactive shell. The
file must be a regular, non-symlink file owned by the current user with no group/world permissions
(for example `chmod 600`), and contain exactly one UTF-8 key line with an optional final newline.
The runner reads it only after every offline task envelope has been reverified, never places the key
or file path in plan/result evidence, and forwards the key only to explicitly allow-listed Provider
subprocesses. `DEEPSEEK_API_KEY` remains supported for CI.

On macOS, an owner may instead pipe the existing Keychain item directly without creating a plaintext
temporary file:

```bash
security find-generic-password -w -s longo-deepseek |
  python3 evals/code/deepseek_pair.py run-polybench ... --credential-stdin
```

`--credential-stdin` accepts only a non-interactive bounded UTF-8 line and is mutually exclusive with
both `DEEPSEEK_API_KEY` and `--credential-file`. Credential input still occurs only after offline
admission and never enters argv, the public plan, or retained result evidence.

Supply one raw `--offline-evidence` file per selected task. Before reading credentials, building adapters or calling the provider, `run-polybench` revalidates the task/image and runtime identities, preparation, offline Maven policy, Surefire test results and container cleanup. Each task’s baseline and any reference verification must use the CPU, memory and PID limits specified in the paid plan. The planned and admitted task sets must match exactly. The public plan records the validated digests.

Run the synthetic OCI and Product gates without pulling an image.

```bash
scripts/verify-harnessbench-evaluator.sh
scripts/verify-harnessbench-workspace.sh
scripts/verify-harnessbench-offline-envelope.sh
scripts/verify-harnessbench-product-probe-stage.sh
scripts/verify-harnessbench-trial.sh
```

`polybench_offline_envelope.py` checks task readiness before a paid trial. It prepares a frozen workspace and Maven cache, then applies a non-model marker patch in a fresh verifier. Preparation and verification must use the same cache policy. The verifier must finish cleanup and retain complete XML evidence with checked digests and independently parsed results. The recorded `contractEvidenceMode` distinguishes two ways to qualify.

- `baseline-failing-tests` requires every expected test to be observed, at least one F2P failure, all P2P tests passing and no build failure.
- `baseline-compile-gap-plus-reference` requires a confirmed baseline compilation failure producing zero XML reports. The reference patch must build and pass all expected F2P and P2P tests with the same frozen cache.

The probe records `modelResults=0` and does not evaluate task success.

Evaluate a real candidate only after a reviewed Docker/Podman engine is available:

```bash
python3 evals/code/polybench_evaluator.py \
  --materialized <materialized-corpus> \
  --task <instance-id> \
  --patch <candidate.patch> \
  --runtime </absolute/path/to/docker-or-podman> \
  --output <new-result.json> \
  --pull
```

Run the Product Host command boundary against an already prepared real workspace/cache with:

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

`RealOciProductProbeIT` is opt-in. It runs fact-reading commands through the Product Host and Local Runtime in a disposable copy of the prepared workspace and command artifacts. It checks `ANSWERED / code.answered`, unchanged original source and cleanup of owned containers. The result binds the tested task, engine and image and records `taskSuccessEvaluated=false`.
