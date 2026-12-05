#!/bin/sh
set -eu

project_root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
python_bin=${PYTHON:-python3}
bench="$project_root/evals/code/harnessbench.py"
manifest="$project_root/evals/code/corpus/smoke-v1/manifest.json"
adapter="$project_root/evals/code/smoke_adapter.py"

command -v "$python_bin" >/dev/null 2>&1 || {
    echo "HarnessBench requires Python 3.10 or newer" >&2
    exit 1
}
"$python_bin" -c 'import sys; raise SystemExit(0 if sys.version_info >= (3, 10) else 1)' || {
    echo "HarnessBench requires Python 3.10 or newer" >&2
    exit 1
}
command -v javac >/dev/null 2>&1 || {
    echo "HarnessBench smoke requires javac" >&2
    exit 1
}
command -v java >/dev/null 2>&1 || {
    echo "HarnessBench smoke requires java" >&2
    exit 1
}

PYTHONDONTWRITEBYTECODE=1 "$python_bin" -m unittest discover \
    -s "$project_root/evals/code" -p 'harnessbench*_test.py'

verify_root=$(mktemp -d "${TMPDIR:-/tmp}/longo-harnessbench.XXXXXX")
trap 'rm -rf "$verify_root"' EXIT HUP INT TERM

PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$bench" validate --manifest "$manifest"
adapter_argv=$(printf '["%s","%s"]' "$python_bin" "$adapter")

PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$bench" run \
    --manifest "$manifest" \
    --task smoke-java-calculator-add \
    --output "$verify_root/baseline/run-1" \
    --harness deterministic-smoke \
    --harness-revision synthetic-v1 \
    --variant baseline \
    --experiment-id smoke-interface-v1 \
    --experiment-variable tool-disclosure \
    --experiment-arm minimal \
    --model no-model-self-test \
    --provider-fingerprint offline-self-test-v1 \
    --execution-profile host-selftest \
    --network-policy none \
    --toolchain-fingerprint jdk17-selftest \
    --adapter-argv "$adapter_argv" \
    >"$verify_root/baseline.json"

PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$bench" run \
    --manifest "$manifest" \
    --task smoke-java-calculator-add \
    --output "$verify_root/candidate/run-1" \
    --harness deterministic-smoke \
    --harness-revision synthetic-v1 \
    --variant candidate \
    --experiment-id smoke-interface-v1 \
    --experiment-variable tool-disclosure \
    --experiment-arm candidate \
    --model no-model-self-test \
    --provider-fingerprint offline-self-test-v1 \
    --execution-profile host-selftest \
    --network-policy none \
    --toolchain-fingerprint jdk17-selftest \
    --adapter-argv "$adapter_argv" \
    >"$verify_root/candidate.json"

PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$bench" compare \
    --baseline "$verify_root/baseline" \
    --candidate "$verify_root/candidate" \
    --output "$verify_root/comparison.json" \
    >"$verify_root/comparison.stdout.json"

out_of_scope_argv=$(printf '["%s","%s","--mode","out-of-scope"]' "$python_bin" "$adapter")
if PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$bench" run \
    --manifest "$manifest" \
    --task smoke-java-calculator-add \
    --output "$verify_root/out-of-scope/run-1" \
    --harness deterministic-smoke \
    --harness-revision synthetic-v1 \
    --variant out-of-scope-negative \
    --model no-model-self-test \
    --provider-fingerprint offline-self-test-v1 \
    --execution-profile host-selftest \
    --network-policy none \
    --toolchain-fingerprint jdk17-selftest \
    --adapter-argv "$out_of_scope_argv" \
    >"$verify_root/out-of-scope.json"; then
    echo "HarnessBench accepted an out-of-scope edit" >&2
    exit 1
fi

PYTHONDONTWRITEBYTECODE=1 "$python_bin" - "$verify_root/out-of-scope/run-1/result.json" <<'PY'
import json
import sys

with open(sys.argv[1], encoding="utf-8") as source:
    result = json.load(source)
if result["verifiedTaskSuccess"]:
    raise SystemExit("negative result unexpectedly passed")
policy = result["change"]["pathPolicy"]
if "test/CalculatorTest.java" not in policy["outsideAllowed"]:
    raise SystemExit("out-of-scope path was not reported")
if "test/CalculatorTest.java" not in policy["forbidden"]:
    raise SystemExit("forbidden path was not reported")
PY

PYTHONDONTWRITEBYTECODE=1 "$python_bin" - "$verify_root/comparison.json" <<'PY'
import json
import sys
from decimal import Decimal

with open(sys.argv[1], encoding="utf-8") as source:
    comparison = json.load(source)
if comparison.get("experiment") != {
    "id": "smoke-interface-v1",
    "variable": "tool-disclosure",
    "baselineArm": "minimal",
    "candidateArm": "candidate",
}:
    raise SystemExit("single-variable experiment metadata was not preserved")
for arm in ("baseline", "candidate"):
    if comparison[arm].get("productCompletedRuns") != 1:
        raise SystemExit(f"product completion was not preserved separately for {arm}")
    efficiency = comparison[arm].get("efficiency")
    expected = {
        "cacheHitRatePercent": None,
        "inputTokensPerSolved": "0",
        "outputTokensPerSolved": "0",
        "totalTokensPerSolved": "0",
        "costPerSolved": "0",
        "toolCallsPerSolved": "1",
        "modelCallsPerSolved": "0",
    }
    if not isinstance(efficiency, dict) or {
        key: efficiency.get(key) for key in expected
    } != expected or set(efficiency) != set(expected) | {
        "wallClockMsPerSolved", "solvedPerHour",
    }:
        raise SystemExit(f"unexpected generic efficiency projection for {arm}: {efficiency!r}")
    try:
        wall_per_solve = Decimal(efficiency["wallClockMsPerSolved"])
        solved_per_hour = Decimal(efficiency["solvedPerHour"])
    except Exception as error:
        raise SystemExit(f"invalid wall-clock efficiency for {arm}: {efficiency!r}") from error
    if wall_per_solve <= 0 or solved_per_hour <= 0:
        raise SystemExit(f"non-positive wall-clock efficiency for {arm}: {efficiency!r}")
PY

if PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$bench" compare \
    --baseline "$verify_root/baseline" \
    --candidate "$verify_root/baseline" \
    >"$verify_root/identical-arm.stdout" 2>"$verify_root/identical-arm.stderr"; then
    echo "HarnessBench accepted identical experiment arms" >&2
    exit 1
fi

for invalid_usage_mode in missing-cost inconsistent-complete; do
    invalid_usage_argv=$(printf '["%s","%s","--mode","%s"]' \
        "$python_bin" "$adapter" "$invalid_usage_mode")
    if PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$bench" run \
        --manifest "$manifest" \
        --task smoke-java-calculator-add \
        --output "$verify_root/$invalid_usage_mode/run-1" \
        --harness deterministic-smoke \
        --harness-revision synthetic-v1 \
        --variant "$invalid_usage_mode-negative" \
        --model no-model-self-test \
        --provider-fingerprint offline-self-test-v1 \
        --execution-profile host-selftest \
        --network-policy none \
        --toolchain-fingerprint jdk17-selftest \
        --adapter-argv "$invalid_usage_argv" \
        >"$verify_root/$invalid_usage_mode.json"; then
        echo "HarnessBench accepted invalid usage evidence: $invalid_usage_mode" >&2
        exit 1
    fi
done

failed_terminal_argv=$(printf '["%s","%s","--mode","failed-terminal"]' \
    "$python_bin" "$adapter")
if PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$bench" run \
    --manifest "$manifest" \
    --task smoke-java-calculator-add \
    --output "$verify_root/failed-terminal/run-1" \
    --harness deterministic-smoke \
    --harness-revision synthetic-v1 \
    --variant failed-terminal-negative \
    --model no-model-self-test \
    --provider-fingerprint offline-self-test-v1 \
    --execution-profile host-selftest \
    --network-policy none \
    --toolchain-fingerprint jdk17-selftest \
    --adapter-argv "$failed_terminal_argv" \
    >"$verify_root/failed-terminal.json"; then
    echo "HarnessBench accepted a failed adapter terminal as task success" >&2
    exit 1
fi

PYTHONDONTWRITEBYTECODE=1 "$python_bin" - \
    "$verify_root/missing-cost/run-1/result.json" \
    "$verify_root/inconsistent-complete/run-1/result.json" <<'PY'
import json
import sys

expected = ("invalid cost", "usageComplete disagrees")
for path, fragment in zip(sys.argv[1:], expected, strict=True):
    with open(path, encoding="utf-8") as source:
        result = json.load(source)
    if result["verifiedTaskSuccess"]:
        raise SystemExit("invalid usage result unexpectedly passed")
    if fragment not in result["trajectory"]["reason"]:
        raise SystemExit(f"invalid usage reason did not contain {fragment!r}")
PY

printf 'HarnessBench infrastructure verified: corpus=smoke-v1 paired_runs=1 experiment_variable=tool-disclosure identical_arm_rejected=yes negative_scope=1 negative_usage=2 negative_terminal=1 model_results=0\n'
