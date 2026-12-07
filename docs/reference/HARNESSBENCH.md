# Longo Code HarnessBench v1 Contract

English | [简体中文](HARNESSBENCH.zh.md)

> Status: Developer Preview evaluation contract. Actual model performance must be demonstrated by the candidate revision, complete task set, and reproducible raw results.
>
> Scope: offline, model-neutral, strictly paired Coding Harness evaluation under `evals/code`.
> Non-goals: production Runtime, database, Session Store, model routing, OS sandbox, or public leaderboard.

## 1. Objective

Code Runtime, App Server, and first-party TUI now form a usable product mechanism, but feature lists cannot determine whether RepoMap, JDT, Skills, AGENTS, compaction, Reviewer, or specialist explorer belong on the default path. HarnessBench gives each new cognitive capability the same null hypothesis:

```text
same source + same prompt + same model/provider + same seed/budget/environment

minimal baseline
vs
one isolated candidate change
```

A capability qualifies for promotion to default Harness only when both development and held-out sets demonstrate stable net benefit.

## 2. Boundary

HarnessBench is an independent repository-local file tool, with no database or resident service. Each Run writes workspace, scratch, bounded logs, trajectory, and `result.json` only inside a caller-specified output directory that did not previously exist. Existing directories are never overwritten. It cannot modify Runtime outcome or write evaluation records to product Session.

The adapter is an independent process:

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

## 3. Frozen tasks

Manifest v1 fixes the following for each task:

- task id/type/language/build system;
- fixture/source revision and canonical tree SHA-256;
- byte-exact prompt file content;
- wall-clock, captured-output, and trajectory limits;
- exact-argv verification commands;
- required, allowed, and forbidden changed paths;
- synthetic/upstream source, training contamination risk, and benchmark eligibility.

Fixture digest mismatch, duplicate JSON keys, unknown fields, escaping relative paths, missing prompt, or invalid budgets fail before execution. Success is determined by behavioral verification and scope facts, not by matching a reference Patch.

The actual development corpus separately freezes the public SWE-PolyBench Verified Java subset in `polybench-java-development-v1.lock.json`: 30 tasks across six repositories, comprising 17 Bug Fix, eight Feature, and five Refactoring tasks. Overall CSV byte size/SHA-256, evaluator commit, each base commit, and each linux/amd64 image digest are pinned. Materializer outputs only original issue, test patch, F2P/P2P, and verifier configuration, deliberately discarding the reference implementation patch. Public tasks have high training-contamination risk and are for development and ablation only, never held-out.

## 4. Adapter and environment

`run` does not invoke a shell. Runner supplies:

```text
HARNESSBENCH_RUN_ID
HARNESSBENCH_TASK_ID
HARNESSBENCH_WORKSPACE
HARNESSBENCH_PROMPT_FILE
HARNESSBENCH_TRAJECTORY_FILE
HARNESSBENCH_MODEL_ID
HARNESSBENCH_SEED
```

By default only PATH, JAVA_HOME, locale, and required OS variables are inherited; HOME/TMPDIR point into this run's output directory. Provider secrets must be authorized individually with `--allow-env`; results record variable names only, never values or reversible digests. Caller must also explicitly supply harness revision, execution/network profile, and toolchain fingerprint instead of hiding differences under a default "current environment." This narrows drift and accidental credential exposure, but Harness adapter and verification process remain Host processes by default, not sandboxes. The product implements digest-pinned OCI `run_command` boundary and synthetic control-plane tests; this isolates only Agent commands, not general HarnessBench Host verification automatically. Public PolyBench tasks have a separate OCI verifier: no Host bind mounts, no Provider credentials forwarded, and tests and result parsing execute in the same digest-pinned `/testbed`. The task workspace preparer creates a temporary networkless container without Host mounts from the same task image, validates frozen base, uses `reset --hard` on a disposable overlay to remove tracked drift left by image build, rechecks clean tree, and copies the actual Git workspace within bounds. It also exports `/root/.m2/repository` into Product Host command HOME outside workspace, with digest and symlink rejection. Static review of pinned Dockerfiles shows that 23/30 are expected to produce Maven cache at build time, 7/30 lack prewarming, and 8/30 modify tracked files; the latter two facts enter the corpus gate. Tasks without offline repository now fail closed instead of temporarily enabling network. Real malicious-repository scenarios still require uid/rootfs and escape exercises on controlled native Linux or existing container engines. Synthetic argv proof cannot replace these runtime facts, and VM is not a product prerequisite.

## 5. Trajectory v1

Trajectory records adapter observations, not product Session. Each line is strict JSON, `schemaVersion=1`, `sequence` increments continuously from 1, and `runId` must match. Allowed closed event kinds:

```text
run.started
model.request / model.response
tool.started / tool.finished
usage
manual.intervention
operation.unknown
run.completed / run.failed
```

Default limits: 4 MiB file, 256 KiB per line, and 10,000 events. First entry must be `run.started`, last a terminal event. Adapter may map original Runtime/App Protocol events, but HarnessBench does not reinterpret their Effect or UNKNOWN.
First-party App adapter binds the content-free Context Manifest of each Provider turn to the corresponding `model.response`, retaining only SHA-256, source identities, message/Context/projection-marker counts, and Tool declaration count, not prompt, code, Tool output, or continuation.

When Tool Result projection occurs, Product Host exposes `context_inspect` as needed. It can read canonical original text in pages by toolCallId and UTF-8 byte offset, or supply a bounded exact literal `query` to find the next match within that Tool result and read from the matching position. Query uses no regex, never crosses current Session, and does not copy original text into Context Manifest.

## 6. Success and metrics

`verifiedTaskSuccess=true` requires all of:

1. Adapter starts normally, does not time out, and exits 0.
2. Every independent verification command starts normally, does not time out, and exits 0.
3. Required changes occurred, with no outside/forbidden paths.
4. Trajectory size, ordering, identity, and terminal framing are valid.
5. Trajectory terminal state is `run.completed`; `run.failed` cannot count as task success even if later behavioral verification happens to pass.

App adapter uses a trimmed view only to check whether prompt is empty. Runtime receives the complete UTF-8 text of the file identified by manifest, without trimming or line-ending normalization. Trajectory also retains SHA-256 of the actual submitted text to verify input boundary.

Results record:

- verified success;
- wall-clock, process timeout/exit, and bounded stdout/stderr digest;
- input/cached/output/reasoning tokens, decimal cost, and whether each is completely reported;
- cache-hit rate, input/output/total tokens per solved task, and cost per solved task derived only when corresponding facts are complete;
- tool calls, known failures, UNKNOWN, and human intervention;
- Context Manifest coverage, distinct digests, source set, projected-marker message count, and last manifest;
- each Provider occurrence's run/turn/model, token/cache/reasoning, TTFT, completion duration, termination, request shape, Context Manifest, and corresponding Context projection receipt from restart-safe Run evidence; by default retains at most the latest 128, explicitly reports omitted count on overflow, and retains no prompt/response body;
- changed files, added/deleted lines, and tree digest;
- comparison fingerprint for source/prompt/model/provider/seed/budget/execution/network.

`compare` accepts only baseline/candidate with fully paired fingerprints; either missing side fails, preventing differences in model, task, or environment from masquerading as Harness gain.

Tool Interface experiments may additionally declare `experiment-id`, `experiment-variable`, and `experiment-arm` for each Run. Allowed variables are only `edit-dialect`, `read-representation`, `search-representation`, `tool-disclosure`, `context-projection`, or `compaction`. Paired comparison requires the same experiment ID/variable and distinct arms, while all task and environment fingerprints still match. This cannot establish from code that only one variable changed, but records experimental intent in results and rejects mixed arms. Review must still inspect actual diff between Harness revisions.

## 7. Verification scope and admission conditions

`scripts/verify-harnessbench.sh` currently establishes:

- strict manifest and fixture digest;
- two results with identical conditions can pair;
- Java behavioral verification passes;
- source edits are recorded;
- extra changes to tests are rejected for outside/forbidden paths even when behavioral tests pass;
- smoke explicitly reports `model_results=0`.

Actual App Protocol adapter prefers cumulative Runtime token/cost from task-final. If Runtime event projection is complete, cumulative input/output must equal the sum of per-turn events or adapter fails. Java Product Provider boundary normalizes cached input and reasoning when actually supplied by Provider; missing fields never masquerade as reported zeros. Harness `usageComplete` is true only when all five fields—input/cached-input/output/reasoning/cost—are reported. App adapter also records `runtimeUsageComplete`, retaining Runtime's narrower completeness fact for input/output/cost only. `compare` reports tokens, cost, number of Runs with each field fully reported, and cache-hit/efficiency metrics per solved task strictly gated by completeness. With no solved tasks or incomplete evidence, output is `null`, not meaningless zero or infinity. General HarnessBench and DeepSeek PolyBench aggregation reuse the same `efficiency_metrics.py`; Provider runner supplies normalized facts only and cannot duplicate or change efficiency definitions.

Beyond success rate, trial and comparison must retain distinct, non-substitutable completion facts. `productCompleted` comes only from valid terminal `run.completed`; PolyBench `behaviorResolved` comes only from fresh-container independent verifier and path policy. Aggregation separately outputs `productCompletedRuns`, `behaviorResolvedRuns`, and `resolvedBehaviorWithoutProductCompletionRuns`. The last means verifier resolved patch behavior but product Run did not complete normally; it remains task failure and cannot use a correct patch to bypass Provider UNKNOWN, failed terminal state, or incomplete usage. These orthogonal facts direct the next experiment to the correct layer rather than introducing an adjustable weight or relaxed success definition.

`evals/code/deepseek_pair.py` provides a same-model DeepSeek paired entry point. Candidate runs through first-party App Protocol and checks Java Product Host provider, model, and reasoning profile after `initialize`. Results bind task set, model and execution configuration, both Harness identities, and usage. UNKNOWN, human intervention, task regression, incomplete usage, or inconsistent development/held-out configuration blocks admission.

Maven prebuild strips Provider credentials; actual adapter receives only explicitly allowed environment variables. `scripts/verify-deepseek-pair.sh` validates these rules using synthetic samples and makes no model calls; its pass belongs to control-logic verification.
Default Harness admission must also pass provider-neutral efficiency gates per solved task. Whenever Minimal Baseline solves at least one task in the set, Candidate's `inputTokensPerSolved`, `totalTokensPerSolved`, and `toolCallsPerSolved` must not regress. Missing, nonfinite, or unverifiable metrics fail; arbitrary "allowed multiplier" must not hide cost. If Baseline solves zero tasks in the complete set, these ratios have no defined denominator. Candidate may continue quality admission based on genuine verified success, but must still satisfy complete usage, zero task regression, zero UNKNOWN, zero human intervention, and development + private held-out sample thresholds. This rule controls default promotion only; it does not delete high-quality, high-cost explicit experimental arms.

Real model results should remain in the caller-specified output directory and be checked alongside corresponding source and artifact revisions. One run, improvement on one task, or success on development set is insufficient as a release basis for a default strategy. Repository synthetic samples validate rejection conditions and metric definitions, not model effectiveness. See [Evaluation Baseline](EVALUATION_BASELINE.md) for the unified machine entry point for Coding, cost, and causal/fault gates. It orchestrates only the authoritative oracles already defined here and by the Reliability manifest, without a parallel scoring system.

For changes to context projection, request shape, concurrency, or final-result policy, establish separate controlled experiments with all other task, model, budget, and environment conditions fixed. Retain all failures and unknowns, and verify the experimental mechanism actually fired. Execution order, cache state, and trajectory differences must enter interpretation.
When PolyBench trial injects complete OCI command configuration, the independent `minimal_oci_shell.ts` gives Minimal Baseline the same frozen mechanical envelope as Product: digest image, explicit Linux platform, `/testbed`, network none, read-only root, drop-all capabilities, resource limits, three controlled writable mounts, Provider credential isolation, cidfile creation proof, and explicit `rm --force` cleanup proof. It does not reuse Java CodeWorkspace or Product Tool semantics, avoiding introduction of Candidate Harness implementation into Baseline, and also avoids miscounting Host/OCI environmental differences as Harness gain.

`deepseek_pair.py plan-polybench/run-polybench` now formally connects this independent Baseline with `polybench_trial.py`. Both sides of every task start from the same materialized contract, digest image, `linux/amd64`, `/testbed`, network-none, CPU/memory/PID, and fresh-container verifier. Before aggregation, remove exactly five experimental-arm fields—harness revision, variant, and adapter program/template digests—and all remaining comparisonInput must yield the same normalized digest. Each side must also have `modelResults=1`, exact matching model profile, nonzero reported input/output usage, and settled trial; any infrastructure failure fails the whole evidence group. Results retain baseline/candidate trial SHA-256 per task, not counting mere Host/OCI differences as Harness benefit.

Public PolyBench remains strictly development-only; its metadata explicitly sets `benchmarkEligible=false` and cannot pretend to be held-out. Private held-out continues to enter final `adjudicate` via reviewed HarnessBench manifest. Repository currently contains neither its tasks nor real model results. Control-plane CI therefore honestly reports `model-results=0` until the operator supplies credentials, materialized development corpus, auditable private held-out, and actual OCI engine, and separately produces and retains original evidence.

Formal `run --purpose held-out` must now explicitly supply `--development-evidence <pair-result.json>`. Before reading Provider credentials, controller revalidates embedded digest, requires at least five development tasks satisfying the corresponding success-rate, efficiency, UNKNOWN, and human-intervention thresholds, and requires exact equality of model and both frozen Harness identities between held-out plan and development evidence. Failure, insufficient samples, or candidate drift fail closed. Final `adjudicate` repeats candidate-identity verification. Thus private held-out only confirms a candidate already frozen and successful in development, avoiding further consumption of confidential task and Provider-token budgets on a direction already known to fail.

Default-strategy admission also requires proof that the cumulative Run budgets actually used by both sides are comparable. Equal per-request output limits do not imply equal model-turn, cumulative-token, tool-call, input-character, and output-character budgets. Without proven cumulative budgets, observed quality remains in `observedQualityPassed`, but `budgetComparability.status=UNVERIFIED` and final `passed=false`. Self-declared `VERIFIED` or identical product names cannot bypass the check.
Formal development entry point:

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

CLI defaults to `deepseek-flash / high / 131072 / polybench-unattended`; the example explicitly pins these values. Every selected task also requires its corresponding `--offline-evidence`, repeating the option for multiple tasks. `--max-output-tokens` is the output limit per model request, not total token or cost budget for the whole experiment. It enters both arms' model profiles and Provider fingerprints, and is passed into actual requests through `LONGO_MAX_OUTPUT_TOKENS`. Runner rejects conflicting existing environment values. Both arms should use the same per-request cap. Credentials supplied through `--credential-file` must be a regular file owned by the current user, non-symlink, with no group/world permissions (e.g. `chmod 600`), containing one UTF-8 key line with optional final newline. Runner revalidates the entire offline envelope before reading credentials; neither secret nor file path enters plan/result evidence, and only explicit Provider subprocesses inherit it. CI can still use `DEEPSEEK_API_KEY`; Maven Product prebuild retains its credential-stripped environment. Noninteractive secret sources such as macOS Keychain may also supply one bounded UTF-8 key line through an anonymous pipe using `--credential-stdin`. It does not accept interactive terminal input or create temporary plaintext files, and is strictly mutually exclusive with the environment variable and `--credential-file`. Example:

```bash
security find-generic-password -w -s longo-deepseek |
  python3 evals/code/deepseek_pair.py run-polybench ... --credential-stdin
```

`scripts/verify-harnessbench-external-corpus.sh` additionally verifies and materializes 30 actual Java tasks from official data pinned by SHA-256, proving no drift in selection record, base commit, test materials, evaluator commit, and 30 container image digests, with no reference implementation in output. It also verifies from the same frozen Dockerfiles the 23 cache-expected tasks, seven requiring separate offline-cache setup, and eight expected to have build-time tracked drift. This gate still does not pull large images or run Agent; these are static preparation conditions, so it continues to report `model_results=0`.

`evals/code/polybench_evaluator.py` independently implements OCI success evaluation for frozen tasks. It accepts only each task's GHCR `image@sha256` and `linux/amd64`, rejecting mutable tags. Container has no network, no Host mounts, drop-all capabilities, no-new-privileges, no Provider credentials, and CPU/memory/PID bounds. It checks/applies test patch first, then candidate patch, executes fixed command in `/testbed`, and parses bounded Surefire XML. Resolved requires every F2P pass and no P2P failures. Inapplicable candidate patches or unsolved tests are settled results; engine/verifier faults are infrastructure failures. The pinned upstream scorer itself does not include test-process exit code in resolved, so local evaluator retains exit evidence without silently changing that condition, additionally requiring complete/parseable XML and no explicit build failure. Differences require actual cross-run adjudication. Task overlay remains writable for build outputs and image caches but has no Host mount. Every path must receive successful `rm --force --volumes` receipt before settlement.
Each result also records SHA-256 of materialized metadata, selected-record set, and individual task contract. External corpus gate passes all 30 materialized contracts through the same strict evaluator parser and all 30 actual test patches through trial's hidden-test path parser, preventing independent drift of generator, candidate scope policy, and execution.

`scripts/verify-harnessbench-evaluator.sh` uses a synthetic Docker surface to establish the preceding argv, order, exact test-set, credential isolation, classification of ordinary unresolved/candidate-patch rejection, mutable-image rejection, prevention of evidence overwrite, and deletion proof. It neither pulls nor runs a real image and likewise explicitly reports `model_results=0`.

`evals/code/polybench_workspace.py` and `scripts/verify-harnessbench-workspace.sh` implement and establish the Agent input side: task-specific digest image, `linux/amd64`, no network/Host mounts/Provider secrets, drop-all capability, no-new-privileges, and resource bounds. Preparation container retains a writable disposable overlay solely to reset build-time drift to frozen HEAD, with no Host directory mounts. It then rechecks clean tracked tree, copies workspace within bounds, and copies/digests bounded Maven repository into command HOME outside workspace. Missing/oversized/symlinked caches or unconfirmed container deletion prevent settlement. Output records preparation facts only, not task success, and fixes `modelResults=0`.

`evals/code/polybench_trial.py` connects preparation, Agent adapter, candidate patch extraction, and fresh-container independent verification into one trial. It first verifies byte-for-byte that Agent has not rewritten `.git` metadata, then uses trusted Git outside workspace, with global/system configuration disabled and explicit git-dir/work-tree, to extract tracked/untracked patch against frozen HEAD. Candidate touching verifier test-patch paths is rejected. Comparison fingerprint binds corpus/task/prompt/image, model/provider/seed, harness revision, model-execution declaration, allowed environment variable names, adapter/runtime digest, structured OCI engine-version identity, prepared command HOME digest, all time/CPU/memory/PID budgets, and Host identity. Adapter failure, empty patch, and unsolved tests remain settled ordinary results; engine/cleanup failure is infrastructure failure. `--model-executed` is only an operator declaration and also requires closed counts of adapter request/response events and nonzero reported input/output usage. It is still not a cryptographic Provider receipt. If any fact is missing, even synthetic `model.response` fabrication or operator declaration fixes `modelResults=0`.

`scripts/verify-harnessbench-trial.sh` has established a complete model-free loop in CI: prepare workspace from actual temporary Git base, fix Product command path to `/testbed`, use Maven cache HOME exported by preparer in Product Host, apply extracted Main patch to fresh checkout, and resolve with independent verifier.
Changes to Test.java, tampered `.git/config`, model declaration without usage, empty patch, adapter exit 7, and invalid resource settings are classified accurately. The whole trial also runs through `podman` symlink → `podman-remote`, proving strict entry retains reviewed client basename while digesting the resolved file. Provider secrets never enter OCI control or persistent evidence; final model score count remains zero.

Code/Product Host OCI command boundary includes image, platform, and resource policy in command digest, retains credentials on Host, and confirms container ownership through the ID file in the Host control directory. Cleanup must be confirmed after command completion. Actual platform verification should jointly examine image cache, Git workspace, Host identity, and subprocess exit; synthetic argv tests alone cannot establish isolation.

## 8. Actual evaluation requirements

Before conducting real evaluation:

1. Revalidate tasks, images, prepared workspaces, and offline dependencies with the current tool version, retaining every input digest.
2. Establish that baseline genuinely fails the target behavior and reference verification is itself valid, and freeze tests and candidate change scope.
3. Freeze the complete trial set, both arm configurations, and execution order; retain all attempts and costs to avoid post-hoc selection of successes.
4. After passing development, verify on an independent reserved set; public tasks cannot serve as private held-out.
5. Report real model effectiveness, control-logic tests, container-platform verification, and protocol conformance separately.

## 9. Reproduction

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

The offline-envelope gate connects preparation and fresh verifier using a fixed nonsemantic marker patch before any model expense. A task may enter model trials only when both sides' frozen Maven settings digest/policy match, XML is complete and parseable, every expected test is observed, each bounded raw XML and digest is retained and reparsed by the admission tool, at least one baseline F2P still fails, all P2P pass, and cleanup settles. It does not determine task success and fixes `modelResults=0`.

For prepared actual workspace/cache, explicitly run Product Host OCI probe:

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

This runner neither installs, creates, nor manages VMs. OCI execution requires caller-provided Docker/Podman; native Linux or existing container environments are recommended. Whether a macOS engine uses virtualization internally is its implementation choice, not a Longo installation dependency. Runner copies workspace/artifacts into a disposable directory and checks every source file remains unchanged before issuing evidence. Evidence package can then be fully verified and aggregated using `polybench_offline_admission.py` on a machine with neither container engine nor VM.

Lower-level entry:

```bash
python3 evals/code/harnessbench.py validate --manifest <manifest>
python3 evals/code/harnessbench.py run ... --adapter-argv '["executable","arg"]'
python3 evals/code/harnessbench.py compare --baseline <dir> --candidate <dir>
```

For single-variable Tool Interface Runs additionally pass:

```bash
--experiment-id <stable-id> \
--experiment-variable <edit-dialect|read-representation|search-representation|tool-disclosure|context-projection|compaction> \
--experiment-arm <arm-id>
```
