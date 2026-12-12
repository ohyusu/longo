# HarnessBench evaluation contract (v1)

English | [简体中文](HARNESSBENCH.zh.md)

HarnessBench compares coding agents under controlled conditions. It records what an adapter submits, checks the changes independently, and measures the resources spent on all attempts. See the [runner guide](../../evals/code/README.md) for commands, configuration and experiment setup.

This is repository-local developer-preview tooling, not a production runtime, session store, model router, sandbox or public leaderboard.

## 1. Objective

When adding a tool, repository index, skill, context projection or reviewer, measure whether it actually helps the agent solve tasks. For a Harness experiment, keep everything except the proposed change fixed:

```text
same source + same prompt + same model/provider + same seed/budget/environment

minimal baseline
vs
one isolated candidate change
```

Promote a default strategy only after it meets the development and independent held-out acceptance rules. A new capability's existence or a successful demonstration is not evidence of improved task performance.

## 2. Boundary

The runner has no database or resident service. Each run writes its workspace, scratch files, bounded logs, trajectory and `result.json` inside a new caller-selected output directory. It refuses to overwrite an existing directory. It does not change product Session records or reinterpret runtime results.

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

The adapter runs as a separate process. After it exits, the runner captures its submission and trajectory. Ordinary verification runs in a separate copy; the PolyBench evaluator uses a fresh task container. The independent test result and path policy determine whether the submission solves the task.

## 3. Frozen tasks

Manifest v1 records each task's ID, type, language, build system, fixture or source revision, tree SHA-256, exact prompt bytes, time/output/trajectory limits, verifier argv, required/allowed/forbidden paths and source/contamination/benchmark eligibility.

Malformed or duplicate-key JSON, unknown fields, path escapes, digest mismatch, missing prompts and invalid budgets reject the run before execution. Behavioral tests and allowed changes determine success; matching a reference implementation is not required.

The public development corpus, `polybench-java-development-v1.lock.json`, selects 30 Java tasks in six repositories: 17 bug fixes, eight features and five refactorings. The lock pins dataset size and SHA-256, evaluator revision, base commits and linux/amd64 image digests. Materialization retains original issues, verifier-only test patches, F2P/P2P and evaluator configuration, discarding reference implementation patches. Public exposure makes these tasks unsuitable for an independent held-out score.

## 4. Adapter and environment

The runner invokes exact argv without a shell and supplies:

```text
HARNESSBENCH_RUN_ID
HARNESSBENCH_TASK_ID
HARNESSBENCH_WORKSPACE
HARNESSBENCH_PROMPT_FILE
HARNESSBENCH_TRAJECTORY_FILE
HARNESSBENCH_MODEL_ID
HARNESSBENCH_SEED
```

By default it inherits PATH, JAVA_HOME, locale and required OS variables, with HOME/TMPDIR under the run output. Allow additional environment variables individually with `--allow-env`; evidence records names, not values. Record the Harness revision, execution/network profile and toolchain identity explicitly.

Ordinary adapters and host verification commands are not automatically sandboxed. The optional Product OCI backend isolates Agent commands, not every verifier or adapter process. The PolyBench preparer creates a disposable container from the fixed image, without network, host mounts or provider credentials. It checks the base commit, resets tracked image-build drift in the disposable overlay, copies the clean Git workspace within limits and prepares a bounded, digested Maven cache outside the workspace. The verifier runs in a separate fresh container.

Static inspection of the pinned Dockerfiles expects a Maven cache in 23 of 30 tasks, seven needing separate preparation and eight with tracked build-time drift. These are preparation facts, not successful trials. For tasks lacking dependencies, use a verified task-specific [Maven hydration artifact](../../evals/code/README.md#polybench-development-tasks); never enable the network during an offline trial. Native Linux or an existing container engine is sufficient. Test actual isolation against hostile repositories separately from synthetic argument tests.

## 5. Trajectory v1

A trajectory is an adapter observation log, not a Session journal. Each line is strict JSON with `schemaVersion=1`, the original `runId` and contiguous `sequence` starting at 1. Event types are:

```text
run.started
model.request / model.response
tool.started / tool.finished
usage
manual.intervention
operation.unknown
run.completed / run.failed
```

The default maximum is 4 MiB per file, 256 KiB per line and 10,000 events. The first event must be `run.started`; the last must be terminal. Mapping product events into this log does not change their original Effect or UNKNOWN semantics.

The first-party App adapter attaches the content-free Context Manifest to the corresponding model response. It retains digests, source identities and message/context/projection/tool counts, not prompt text, code, tool output or continuation content. When a projected tool result needs inspection, Product Host exposes `context_inspect`: read original text in pages by toolCallId and UTF-8 byte offset, optionally searching for a bounded literal query within that result. It does not use regex, cross Sessions or copy the original text into the manifest.

## 6. Success and metrics

A task has `verifiedTaskSuccess=true` only when:

1. The adapter starts and exits normally with code 0, without timeout.
2. Every independent verification command starts and exits normally with code 0, without timeout (the generic host runner).
3. Required changes occur and no forbidden or out-of-scope path changes occur.
4. Trajectory limits, identities, ordering and terminal framing are valid.
5. The trajectory ends in `run.completed` with no manual intervention or unknown operation.

The generic archive reader checks the retained task contract digest, planned command count, expanded arguments and working directories, process outcomes, applicable input guard checkpoints, path policy and original trajectory. An unsupported success claim remains in the denominator under `successEvidenceUnverified`. PolyBench also requires changes confined to Java production sources under `src/main/java` in a module.

The prompt is passed as exact UTF-8 bytes; trimming only checks whether the prompt is empty. The submitted text digest is also retained.

Report success, elapsed time, exit/timeout facts, bounded log digests, usage and reporting flags, tool calls/failures, UNKNOWN, interventions, changes and input fingerprints. For each model occurrence, retain run/turn/model, token/cache/reasoning usage, first output latency, completion time, termination, request shape, content-free Context Manifest and its projection receipt. The default occurrence history retains up to the latest 128 and reports omitted counts. Context aggregates include coverage, distinct digests, sources, projection-marker count and the last manifest. Prompt/response bodies are not part of these metrics.

The default `same-model` comparison pairs task and trial identities with identical model/provider and mechanical inputs. Missing results on either side fail. The explicit `recommended-config` track also permits model/provider differences; its results compare systems, not Harness-only improvements.

For a tool interface experiment, declare an experiment ID, one variable and distinct arms. Allowed generic variables are edit-dialect, read-representation, search-representation, tool-disclosure, context-projection and compaction. Pairing checks these declarations and all other required inputs. Inspect actual source diffs to verify the intended single change.

## 7. Verification scope and admission conditions

### What the reports establish

`scripts/verify-harnessbench.sh` checks manifests and fixture digests, synthetic paired runs, Java behavioral verification, change capture and rejection of out-of-scope edits even when tests pass. This smoke run reports `model_results=0`.

The App Protocol adapter uses cumulative terminal usage and checks it against per-turn events when their projection is complete. Missing cached or reasoning tokens are not reported zeros. `usageComplete` requires all five dimensions (input, cached input, output, reasoning and cost); `runtimeUsageComplete` covers only the runtime's input/output/cost claim. Both general and DeepSeek paired aggregation use `efficiency_metrics.py`. Missing required facts or zero solves produce null for affected ratios. All attempts, including failed ones, count toward their numerators.

Keep product completion and verifier resolution separate: `productCompletedRuns`, `behaviorResolvedRuns` and `resolvedBehaviorWithoutProductCompletionRuns` show which boundary failed. A patch that passes behavior checks while its product Run failed is not a successful task.

### Admit a real comparison

The DeepSeek controller runs the Product through the first-party App adapter and checks effective provider, model and reasoning profile after initialization. Maven prebuild strips provider credentials; the adapter gets only explicitly allowed credentials. The synthetic controller checks make no paid calls.

For default-strategy admission, reject task regressions, UNKNOWN, human intervention, incomplete required usage and mismatched identities or budgets. If the minimal baseline solves at least one task, candidate input tokens, total tokens and tool calls per solve must not regress. A zero-solve baseline has undefined ratios; a candidate can qualify on real verified success subject to the remaining gates. Experimental arms may still be retained even when unsuitable as defaults.

Public PolyBench is development-only and has `benchmarkEligible=false`. Held-out execution requires a digest-valid `--development-evidence` covering at least five tasks that pass the applicable development gate, the same model and both Harness identities, and a separate `--held-out-attestation` outside the repository. Final adjudication repeats candidate identity checks. Follow the [private corpus sealing instructions](../../evals/code/README.md#provider-paired-controller).

Pair actual cumulative Run budgets, not just per-request output caps: model turns, input/output tokens, tool calls, input/output characters and duration must be comparable. Unproven budgets can retain `observedQualityPassed` but result in `budgetComparability.status=UNVERIFIED` and `passed=false`. A self-declared flag does not prove comparability. Fix trial order, cache state and the one experimental variable before running; retain failures and verify the mechanism was exercised.

Both PolyBench adapters use the same digest image, platform, /testbed, offline policy, CPU/memory/PID bounds and independent fresh-container verifier. The minimal baseline uses its own OCI shell implementation, not Product tools. It uses a read-only command root, controlled writable mounts, credential isolation, container ID and deletion checks. The pairing code excludes exactly six arm identity fields: `harness`, `harnessRevision`, `variant`, `adapterCommandTemplateSha256`, `adapterProgramSha256` and `adapterInputsSha256`. It also normalizes the declared experiment arm (and the reasoning-specific provider fingerprint where applicable). The remaining mechanical inputs must match. Each trial must settle, bind its expected profile, report nonzero input/output usage and have `modelResults=1`. Any infrastructure failure rejects the evidence group. Per-task trial digests are retained.

The following is a real development run, which requires a caller-provided engine and model credentials:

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

These are the PolyBench defaults (deepseek-flash, high, 131072, polybench-unattended). Repeat `--offline-evidence` for every selected task. The output cap applies to each model request, not the full experiment; `LONGO_MAX_OUTPUT_TOKENS` carries it to the adapters, and conflicting ambient values are rejected. Credentials may come from a mode-0600 regular owner-controlled non-symlink file containing one UTF-8 key line, or the CI environment. After offline admission, a noninteractive pipe is another option:

```bash
security find-generic-password -w -s longo-deepseek |
  python3 evals/code/deepseek_pair.py run-polybench ... --credential-stdin
```

`--credential-stdin`, `--credential-file` and DEEPSEEK_API_KEY are mutually exclusive. Secrets and credential paths do not enter evidence. No interactive terminal input or temporary plaintext file is needed.

### How the PolyBench trial is verified

The external corpus gate materializes 30 pinned tasks and checks the selection, source revisions, image digests, test materials and Dockerfile preparation conditions. It validates each contract through the evaluator parser and each test patch through the trial's hidden-path parser. It does not pull large images or run a model.

`polybench_evaluator.py` accepts only the task-specific GHCR image digest on linux/amd64. The verifier uses no network or host bind mounts, drops Linux capabilities, sets no-new-privileges and bounds resources. It applies the test patch before the candidate patch and runs the fixed command in /testbed. Success requires complete parseable Surefire XML, an observed pass for every expected F2P and P2P test, and no build failure. Missing or skipped P2P tests do not count as passes. The pinned upstream scorer does not include process exit code directly in resolved; the local evaluator retains that fact and the additional XML/build evidence. Inapplicable patches and failing tests settle as unresolved, while engine/control/cleanup errors are infrastructure failures. A writable disposable root overlay permits builds, and successful `rm --force --volumes` is required before settlement. This is the isolated benchmark verifier's cleanup rule, not the durable Product command recovery contract; the latter requires the original execution domain's exit evidence, non-force removal and exact-ID absence.

The workspace preparer checks the base, removes image-build drift on its disposable overlay and copies the bounded clean tree and Maven cache (or verified hydration artifact), rejecting invalid cache paths/digests or unconfirmed deletion. The trial checks unchanged .git metadata and extracts the candidate patch with trusted host Git and explicit work-tree/git-dir, without global/system Git configuration. Touching verifier test paths fails scope policy. Its fingerprint binds all task, image, prompt, model, adapter, cache, engine, resource and host facts. `--model-executed` is an operator declaration, not a cryptographic provider receipt; balanced model events and reported nonzero input/output usage are also required.

The evaluator, workspace and trial scripts use controlled fake engines or local fixtures to test argument construction, cache handling, ordering, scope, failure classification, resource receipts and cleanup. The trial tests also exercise the podman symlink to podman-remote, tampered Git metadata, forbidden test edits, adapter exit 7 and missing usage. These tests are not real model scores. Check actual engine identity, source preservation, resource bounds and cleanup on the target platform.

## 8. Actual evaluation requirements

Before publishing a model or Harness comparison, retain the original task schedule, source and artifact revisions, input digests and all results. Verify the task baseline is unresolved, the verifier is valid and the allowed changes are frozen. Run the reserved private set only after development passes. Report real model results separately from synthetic runner tests, actual platform probes and protocol conformance. Use the [evaluation baseline](EVALUATION_BASELINE.md) for the model-free checks.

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

The offline-envelope check prepares the workspace/cache and runs the independent verifier with a fixed nonsemantic marker patch. It requires matching frozen Maven settings/policy, complete retained/reparsed XML, every expected test observed, at least one F2P still failing, all P2P passing, no build failure and confirmed cleanup. It checks readiness, not task success, and reports `modelResults=0`.

For an already prepared workspace/cache, run the Product command-boundary probe:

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

This runner uses an existing engine, not VM installation or management. It copies the workspace and artifacts into a disposable directory and checks the original files remain unchanged. The resulting offline evidence can be checked and aggregated with `polybench_offline_admission.py` without an engine.

Generic runner commands:

```bash
python3 evals/code/harnessbench.py validate --manifest <manifest>
python3 evals/code/harnessbench.py run ... --adapter-argv '["executable","arg"]'
python3 evals/code/harnessbench.py compare --baseline <dir> --candidate <dir>
```

For a single-variable tool interface experiment, also pass:

```bash
--experiment-id <stable-id> \
--experiment-variable <edit-dialect|read-representation|search-representation|tool-disclosure|context-projection|compaction> \
--experiment-arm <arm-id>
```
