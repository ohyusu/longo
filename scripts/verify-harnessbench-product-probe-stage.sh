#!/bin/sh
set -eu

project_root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
python_bin=${PYTHON:-python3}

PYTHONDONTWRITEBYTECODE=1 "$python_bin" \
    "$project_root/evals/code/polybench_product_probe_stage_gate.py"
