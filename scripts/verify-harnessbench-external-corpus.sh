#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
lock=$project_root/evals/code/corpus/polybench-java-development-v1.lock.json
verification_root=$(mktemp -d "${TMPDIR:-/tmp}/longo-polybench-corpus.XXXXXX")
dataset=$verification_root/test.csv
materialized=$verification_root/materialized

cleanup() {
    case "$verification_root" in
        "${TMPDIR:-/tmp}"/longo-polybench-corpus.*)
            rm -rf "$verification_root"
            ;;
        *)
            echo "Refusing to remove unexpected verification path: $verification_root" >&2
            ;;
    esac
}
trap cleanup EXIT HUP INT TERM

command -v curl >/dev/null 2>&1 || {
    echo "External corpus verification requires curl" >&2
    exit 1
}

python3 "$project_root/evals/code/polybench_corpus.py" \
    validate-lock --lock "$lock"
curl --fail --location --silent --show-error \
    --output "$dataset" \
    https://huggingface.co/datasets/AmazonScience/SWE-PolyBench_Verified/resolve/main/test.csv
python3 "$project_root/evals/code/polybench_corpus.py" \
    materialize \
    --lock "$lock" \
    --dataset "$dataset" \
    --output "$materialized"

prompt_count=$(find "$materialized/prompts" -type f -name '*.md' | wc -l | tr -d ' ')
verifier_count=$(find "$materialized/verifier" -type f -name '*.json' | wc -l | tr -d ' ')
if [ "$prompt_count" -ne 30 ] || [ "$verifier_count" -ne 30 ]; then
    echo "External corpus did not materialize exactly 30 prompt/verifier pairs" >&2
    exit 1
fi
if grep -R -F -q '"goldPatch"' "$materialized"; then
    echo "External development corpus leaked a gold patch" >&2
    exit 1
fi
if ! grep -F -q '"goldPatchIncluded": false' "$materialized/metadata.json"; then
    echo "External corpus metadata did not record the gold-patch boundary" >&2
    exit 1
fi

PYTHONDONTWRITEBYTECODE=1 python3 - \
    "$project_root/evals/code" "$materialized" <<'PY'
import sys
from pathlib import Path

sys.path.insert(0, sys.argv[1])
from polybench_evaluator import load_contract  # noqa: E402
from polybench_trial import hidden_test_paths  # noqa: E402

root = Path(sys.argv[2]).resolve(strict=True)
contracts = sorted((root / "verifier").glob("*.json"))
prewarmed = 0
tracked_drift = 0
for contract in contracts:
    _, verifier, _, _ = load_contract(root, contract.stem)
    hidden_test_paths(verifier["testPatch"])
    dockerfile = verifier["dockerfile"]
    if "mvn " in dockerfile or "./mvnw " in dockerfile:
        prewarmed += 1
    if "sed -i" in dockerfile or "rm -rf ./guava-gwt" in dockerfile:
        tracked_drift += 1
if len(contracts) != 30:
    raise SystemExit("PolyBench evaluator did not validate exactly 30 task contracts")
if prewarmed != 23 or tracked_drift != 8:
    raise SystemExit("frozen task-image preparation facts drifted")
print(
    "PolyBench evaluator contracts verified: tasks=30 strict_schema=yes "
    "hidden_test_paths=yes maven_cache_expected=23 cache_setup_required=7 "
    "tracked_drift_expected=8"
)
PY

DEEPSEEK_API_KEY=must-not-enter-public-plan \
PYTHONDONTWRITEBYTECODE=1 python3 "$project_root/evals/code/deepseek_pair.py" \
    plan-polybench \
    --materialized "$materialized" \
    --provider-fingerprint deepseek-control-plane-v1 \
    --toolchain-fingerprint jdk17-bun1.3.14 \
    --baseline-revision minimal-shell-control-v1 \
    --candidate-revision longo-product-control-v1 \
    >"$verification_root/deepseek-pair-plan.json"

PYTHONDONTWRITEBYTECODE=1 python3 - \
    "$verification_root/deepseek-pair-plan.json" <<'PY'
import json
import sys
from pathlib import Path

plan = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
encoded = json.dumps(plan, sort_keys=True)
if plan.get("kind") != "compileflow.deepseek-pair-plan":
    raise SystemExit("PolyBench DeepSeek plan kind drifted")
if plan.get("manifest", {}).get("purpose") != "development":
    raise SystemExit("public PolyBench plan was not development-only")
if len(plan.get("manifest", {}).get("tasks", [])) != 30:
    raise SystemExit("public PolyBench plan did not bind all 30 contracts")
model = plan.get("modelProfile", {}).get("model")
if model != "deepseek-flash":
    raise SystemExit(f"public PolyBench plan selected {model!r}; expected 'deepseek-flash'")
if plan.get("execution", {}).get("executionProfile") != "polybench-unattended":
    raise SystemExit("public PolyBench plan did not bind the unattended profile")
if plan.get("execution", {}).get("networkPolicy") != "none":
    raise SystemExit("public PolyBench plan did not bind the networkless tool envelope")
if "_adapterArgv" in plan or "must-not-enter-public-plan" in encoded:
    raise SystemExit("public PolyBench plan leaked private adapter or credential material")
print("PolyBench same-OCI paired plan verified: tasks=30 model=deepseek-flash secret-free=yes")
PY

if python3 "$project_root/evals/code/polybench_corpus.py" \
        materialize \
        --lock "$lock" \
        --dataset "$dataset" \
        --output "$materialized" \
        >"$verification_root/existing-output.stdout" \
        2>"$verification_root/existing-output.stderr"; then
    echo "External corpus unexpectedly overwrote an existing output" >&2
    exit 1
fi
if ! grep -F -q 'output already exists; refusing to overwrite' \
        "$verification_root/existing-output.stderr"; then
    echo "External corpus existing-output rejection was not actionable" >&2
    exit 1
fi

tampered_dataset=$verification_root/tampered.csv
cp "$dataset" "$tampered_dataset"
printf 'x' >> "$tampered_dataset"
if python3 "$project_root/evals/code/polybench_corpus.py" \
        materialize \
        --lock "$lock" \
        --dataset "$tampered_dataset" \
        --output "$verification_root/tampered-output" \
        >"$verification_root/tampered.stdout" \
        2>"$verification_root/tampered.stderr"; then
    echo "External corpus unexpectedly accepted a tampered dataset" >&2
    exit 1
fi
if ! grep -F -q 'dataset byte size mismatch' "$verification_root/tampered.stderr"; then
    echo "External corpus tamper rejection was not attributable" >&2
    exit 1
fi

printf 'External JVM development corpus verified: tasks=30 repositories=6 categories=17-bug/8-feature/5-refactoring image_digests=30 maven_cache_expected=23 cache_setup_required=7 tracked_drift_expected=8 paired_plan=yes overwrite_rejected=yes tamper_rejected=yes model_results=0\n'
