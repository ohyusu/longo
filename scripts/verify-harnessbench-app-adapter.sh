#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
python_bin=${PYTHON:-python3}
verification_root=$(mktemp -d "${TMPDIR:-/tmp}/longo-harnessbench-app.XXXXXX")

cleanup() {
    case "$verification_root" in
        "${TMPDIR:-/tmp}"/longo-harnessbench-app.*)
            rm -rf "$verification_root"
            ;;
        *)
            echo "Refusing to remove unexpected HarnessBench path: $verification_root" >&2
            ;;
    esac
}
trap cleanup EXIT HUP INT TERM

if ! command -v bun >/dev/null 2>&1 || [ "$(bun --version)" != "1.3.14" ]; then
    echo "Bun 1.3.14 is required for the HarnessBench App Protocol adapter" >&2
    exit 1
fi
command -v "$python_bin" >/dev/null 2>&1 || {
    echo "Python 3 is required for HarnessBench" >&2
    exit 1
}
command -v java >/dev/null 2>&1 || {
    echo "Java is required for the real App Protocol fixture" >&2
    exit 1
}

cd "$project_root/product/clients/typescript"
bun install --frozen-lockfile --ignore-scripts --registry=https://registry.npmjs.org
./node_modules/.bin/tsc --noEmit -p "$project_root/evals/code/tsconfig.json"

cd "$project_root"
# Resolve this checkout's fixture before entering the benchmark's isolated home.
# The subprocess stdout then contains only the actual App Server protocol.
"$project_root/mvnw" -B -ntp -q -pl :longo-app-server -am -DskipTests install
classpath_file=$verification_root/app-server-test-classpath
"$project_root/mvnw" -B -ntp -q -pl :longo-app-server -DincludeScope=test \
    -Dmdep.outputFile="$classpath_file" \
    org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath

adapter_argv=$("$python_bin" - "$project_root" "$classpath_file" <<'PY'
import json
import os
import sys
from pathlib import Path

root = sys.argv[1]
target = Path(root) / "product/longo-app-server/target"
classpath = os.pathsep.join([str(target / "test-classes"), str(target / "classes"),
                             Path(sys.argv[2]).read_text().strip()])
print(json.dumps([
    "bun", root + "/evals/code/app_protocol_adapter.ts",
    "--runtime-command", "java",
    "--runtime-cwd", root,
    "--runtime-arg", "-Dlongo.runtime.version=harnessbench-app-smoke",
    "--runtime-arg", "-Dlongo.golden.scenario=patch",
    "--runtime-arg", "-cp", "--runtime-arg", classpath,
    "--runtime-arg", "io.github.ohyusu.longo.appserver.LongoAppServerMain",
    "--auto-approve-profile", "trusted-fixture-selftest",
], separators=(",", ":")))
PY
)

PYTHONDONTWRITEBYTECODE=1 "$python_bin" evals/code/harnessbench.py run \
    --manifest evals/code/corpus/smoke-v1/manifest.json \
    --task smoke-java-calculator-add \
    --output "$verification_root/run" \
    --harness longo-app-protocol \
    --harness-revision product-adapter-v1 \
    --variant minimal-code-four-tools \
    --model no-model-scripted-fixture \
    --provider-fingerprint offline-scripted-fixture-v1 \
    --execution-profile trusted-fixture-selftest \
    --network-policy none \
    --toolchain-fingerprint jdk17-bun1.3.14 \
    --adapter-argv "$adapter_argv" \
    >"$verification_root/result.stdout.json"

PYTHONDONTWRITEBYTECODE=1 "$python_bin" - "$verification_root/run/result.json" <<'PY'
import json
import sys
from pathlib import Path

result_path = Path(sys.argv[1])
with result_path.open(encoding="utf-8") as source:
    result = json.load(source)
if result["verifiedTaskSuccess"] is not True:
    raise SystemExit("App Protocol product-path smoke was not independently verified")
if result["trajectory"]["valid"] is not True:
    raise SystemExit("App Protocol adapter trajectory was invalid")
if result["metrics"]["toolCalls"] != 2:
    raise SystemExit("App Protocol adapter did not observe both product tool calls")
reuse = result["metrics"].get("contentFreeToolInputReuse")
if (
    not isinstance(reuse, dict)
    or reuse.get("scheme") != "run-local-tool-input-hmac-sha256-v1"
    or reuse.get("complete") is not True
    or reuse.get("toolCalls") != 2
    or reuse.get("reportedToolCalls") != 2
    or reuse.get("distinctInputs") != 2
    or reuse.get("exactRepeatCalls") != 0
    or reuse.get("exactRepeatAfterSuccessCalls") != 0
):
    raise SystemExit("App Protocol adapter did not preserve private exact Tool-input identity")
phase = result["metrics"].get("contentFreePhaseAttribution")
if (
    not isinstance(phase, dict)
    or phase.get("scheme") != "successful-mutation-then-admitted-verification-v2"
    or phase.get("contentRetained") is not False
    or not isinstance(phase.get("firstSuccessfulMutationSequence"), int)
    or phase.get("firstSuccessfulMutationTool") != "apply_patch"
    or phase.get("admittedVerificationAvailable") is not True
    or not isinstance(phase.get("admittedVerificationToolFinishedSequence"), int)
    or phase["admittedVerificationToolFinishedSequence"]
       <= phase["firstSuccessfulMutationSequence"]
    or phase.get("retainedVerificationAttemptToolFinishedSequences")
       != [phase["admittedVerificationToolFinishedSequence"]]
    or phase.get("successfulCommandsAfterMutationBeforeAdmittedVerification") != 0
    or phase.get("retainedVerificationAttemptsAfterMutationBeforeAdmittedVerification") != 0
    or phase.get("otherSuccessfulCommandsAfterMutationBeforeAdmittedVerification") != 0
):
    raise SystemExit("App Protocol adapter did not preserve content-free phase boundaries")
timing = result["metrics"].get("contentFreeTiming")
if (
    not isinstance(timing, dict)
    or timing.get("scheme") != "monotonic-agent-milestones-v1"
    or timing.get("clockComplete") is not True
    or not isinstance(timing.get("firstModelResponseMs"), int)
    or not isinstance(timing.get("firstSuccessfulMutationMs"), int)
    or not isinstance(timing.get("admittedVerificationMs"), int)
    or not isinstance(timing.get("runtimeTerminalMs"), int)
    or not isinstance(timing.get("postAdmissionWasteMs"), int)
    or timing["firstModelResponseMs"] > timing["firstSuccessfulMutationMs"]
    or timing["firstSuccessfulMutationMs"] > timing["admittedVerificationMs"]
    or timing["admittedVerificationMs"] > timing["runtimeTerminalMs"]
    or timing["postAdmissionWasteMs"]
       != timing["runtimeTerminalMs"] - timing["admittedVerificationMs"]
    or result.get("agentDurationSource") != "trajectory-runtime-terminal"
    or result.get("agentDurationMs") != timing["runtimeTerminalMs"]
    or timing.get("toolTimingComplete") is not True
    or timing.get("maxConcurrentTools") != 1
    or timing.get("parallelToolSavedMs") != 0
    or timing.get("toolExecutionWallMs", -1) < 0
    or timing.get("agentNonToolWallMs", -1) < 0
    or timing["toolExecutionWallMs"] + timing["agentNonToolWallMs"]
       != timing["runtimeTerminalMs"]
):
    raise SystemExit("App Protocol adapter did not preserve monotonic Runtime milestones")
if result["change"]["paths"] != ["src/Calculator.java"]:
    raise SystemExit("App Protocol product path polluted the task workspace")
if result["metrics"]["usage"] != {
    "inputTokens": 0,
    "cachedInputTokens": 0,
    "outputTokens": 0,
    "reasoningTokens": 0,
    "cost": "0",
    "inputTokensReported": False,
    "cachedInputTokensReported": False,
    "outputTokensReported": False,
    "reasoningTokensReported": False,
    "costReported": False,
    "complete": False,
}:
    raise SystemExit("App Protocol product path did not preserve incomplete usage evidence")
provider_performance = result["metrics"].get("providerPerformance")
if (
    not isinstance(provider_performance, dict)
    or provider_performance.get("reported") is not False
    or provider_performance.get("retryAttempts") is not None
    or provider_performance.get("retryBackoffMs") is not None
    or provider_performance.get("retryFailureCodes") != []
    or provider_performance.get("firstEventP95Ms") is not None
    or provider_performance.get("completionP95Ms") is not None
):
    raise SystemExit("scripted Product path fabricated unavailable Provider performance evidence")
with (result_path.parent / "trajectory.jsonl").open(encoding="utf-8") as source:
    trajectory = [json.loads(line) for line in source]
if trajectory[0].get("promptSha256") != result["comparisonInput"]["promptSha256"]:
    raise SystemExit("App Protocol adapter changed the frozen prompt bytes")
input_id = trajectory[0].get("inputId")
if not isinstance(input_id, str) or not input_id.startswith("input_") or len(input_id) != 70:
    raise SystemExit("App Protocol adapter did not record a stable bounded input identity")
session_id = trajectory[0].get("productSessionId")
if not isinstance(session_id, str) or not session_id.startswith("session_") or len(session_id) != 72:
    raise SystemExit("App Protocol adapter did not record a stable Product Session identity")
approved_tools = [event for event in trajectory
                  if event.get("type") == "tool.started" and "approval" in event]
if len(approved_tools) != 2:
    raise SystemExit("App Protocol adapter did not preserve both exact-call approvals")
for event in approved_tools:
    approval = event["approval"]
    complete = all((
        approval.get("requestedAs") == "MANUAL",
        approval.get("outcome") == "APPROVED",
        approval.get("scope") == "ONCE",
        len(approval.get("argumentsSha256", "")) == 64,
        bool(approval.get("effectKind")),
        bool(approval.get("policy")),
    ))
    if not complete:
        raise SystemExit("App Protocol adapter approval evidence is incomplete")
    if (
        event.get("inputKind") != "JSON"
        or not isinstance(event.get("inputCharacters"), int)
        or event["inputCharacters"] <= 0
        or len(event.get("inputFingerprint", "")) != 64
        or event["inputFingerprint"] == approval.get("argumentsSha256")
    ):
        raise SystemExit("App Protocol adapter exposed or omitted private Tool-input identity")
if trajectory[-1].get("runtimeUsageComplete") is not False:
    raise SystemExit("App Protocol adapter did not preserve Runtime usage completeness")
PY

printf '%s\n' \
    'HarnessBench App Protocol product path verified: exact_approvals=2 tool_calls=2 usage_complete=false independent_verification=yes model_results=0'
