#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
python_bin=${PYTHON:-python3}

command -v "$python_bin" >/dev/null 2>&1 || {
    echo "Python >=3.10 is required for the DeepSeek paired evidence gate" >&2
    exit 1
}
# Reuse the controller's version admission before tests or adapter tooling.
PYTHONDONTWRITEBYTECODE=1 "$python_bin" "$project_root/evals/code/deepseek_pair.py" --help >/dev/null
command -v npx >/dev/null 2>&1 || {
    echo "npx is required to run the pinned Bun 1.3.14 evidence adapters" >&2
    exit 1
}

cd "$project_root"
PYTHONDONTWRITEBYTECODE=1 "$python_bin" -m unittest discover \
    -s evals/code -p 'deepseek_pair*_test.py'
PYTHONDONTWRITEBYTECODE=1 "$python_bin" -m unittest discover \
    -s evals/code -p 'provider_meter*_test.py'
PYTHONDONTWRITEBYTECODE=1 "$python_bin" -m unittest discover \
    -s evals/code -p 'run_limits_evidence_test.py'
PYTHONDONTWRITEBYTECODE=1 "$python_bin" -m unittest discover \
    -s evals/code -p 'polybench_trial_test.py'
PYTHONDONTWRITEBYTECODE=1 "$python_bin" evals/code/deepseek_pair.py \
    aggregate-reasoning-polybench --help >/dev/null
PYTHONDONTWRITEBYTECODE=1 "$python_bin" evals/code/deepseek_pair.py \
    recover-reasoning-polybench --help >/dev/null
PYTHONDONTWRITEBYTECODE=1 "$python_bin" evals/code/deepseek_pair.py \
    seal-held-out --help >/dev/null

cd "$project_root/product/clients/typescript"
./node_modules/.bin/tsc --noEmit -p "$project_root/evals/code/tsconfig.json"

cd "$project_root"
sh scripts/verify-app-protocol-cross-language.sh

cd "$project_root/evals/code"
npx --yes bun@1.3.14 test \
    app_protocol_provider_profile.test.ts \
    app_protocol_usage.test.ts \
    minimal_shell_adapter.test.ts

printf '%s\n' 'Paired evaluation contracts verified; historical run results are not part of this gate.'
