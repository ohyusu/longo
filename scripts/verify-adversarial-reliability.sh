#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"

manifest=evals/reliability/scenarios-v1.json
python_bin=${PYTHON:-python3}

if ! command -v jq >/dev/null 2>&1; then
    echo "Adversarial reliability verification requires jq" >&2
    exit 1
fi

jq -e '
    .schemaVersion == 1
    and .suite == "longo-adversarial-reliability-v1"
    and (.principle | type == "string" and length > 0)
    and (.scenarios | type == "array" and length > 0)
    and (([.scenarios[].id] | length) == ([.scenarios[].id] | unique | length))
    and all(.scenarios[];
        (.id | type == "string" and length > 0)
        and (.status == "AUTOMATED" or .status == "OPEN_EXTERNAL")
        and (.invariant | type == "string" and length > 0)
        and (.oracle | type == "string" and length > 0)
        and (.evidence | type == "array")
        and (if .status == "AUTOMATED"
             then (.evidence | length > 0)
                  and all(.evidence[];
                      (.module | type == "string" and length > 0)
                      and (.test | type == "string" and length > 0)
                      and (.methods | type == "array" and length > 0)
                      and all(.methods[]; type == "string" and length > 0))
             else (.evidence | length == 0)
             end))
' "$manifest" >/dev/null

benchmark_modules=$(jq -r '
    [.scenarios[]
     | select(.status == "AUTOMATED")
     | .evidence[].module
     | ":" + .]
    | unique
    | join(",")
' "$manifest")

benchmark_tests=$(jq -r '
    [.scenarios[]
     | select(.status == "AUTOMATED")
     | .evidence[]]
    | group_by(.test)
    | map(.[0].test + "#" + ([.[].methods[]] | unique | join("+")))
    | join(",")
' "$manifest")

if [ -z "$benchmark_modules" ] || [ -z "$benchmark_tests" ]; then
    echo "Adversarial reliability manifest contains no automated evidence" >&2
    exit 1
fi

# Product evidence is part of this gate, not part of the default SDK reactor.
# Build with the reviewed CompileFlow artifacts available in the selected Maven repository.
command -v "$python_bin" >/dev/null 2>&1 || {
    echo "Adversarial reliability verification requires Python 3" >&2
    exit 1
}
"$python_bin" - <<'PY'
import unittest
suite = unittest.defaultTestLoader.discover("evals/reliability", pattern="verify_reports_test.py")
if not suite.countTestCases() or not unittest.TextTestRunner().run(suite).wasSuccessful():
    raise SystemExit("Reliability report tests missing or failed")
PY
reports_not_before=$("$python_bin" -c 'import time; print(time.time())')
"$project_root/mvnw" -B -ntp \
    -Pmanaged-product \
    -pl "$benchmark_modules" \
    -am \
    -Dsurefire.failIfNoSpecifiedTests=false \
    "-Dlongo.reliability.execution=${LONGO_RELIABILITY_EXECUTION:-standalone}" \
    "-Dtest=$benchmark_tests" \
    clean test

# A green reactor with failIfNoSpecifiedTests=false does not prove that each
# requested class and method ran. Require fresh, successful, exact test reports.
"$python_bin" "$project_root/evals/reliability/verify_reports.py" \
    "$manifest" "$reports_not_before" --project-root "$project_root"
automated_count=$(jq '[.scenarios[] | select(.status == "AUTOMATED")] | length' "$manifest")
open_count=$(jq '[.scenarios[] | select(.status == "OPEN_EXTERNAL")] | length' "$manifest")
printf 'Adversarial reliability verified: automated=%s open-external=%s\n' \
    "$automated_count" "$open_count"
