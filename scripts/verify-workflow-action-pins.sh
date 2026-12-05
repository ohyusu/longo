#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"

workflow_dir=.github/workflows
if [ ! -d "$workflow_dir" ]; then
    echo "GitHub workflow directory is missing: $workflow_dir" >&2
    exit 1
fi

set --
for workflow in "$workflow_dir"/*.yml "$workflow_dir"/*.yaml; do
    [ -f "$workflow" ] || continue
    set -- "$@" "$workflow"
done
if [ "$#" -eq 0 ]; then
    echo "No GitHub workflows were found: $workflow_dir" >&2
    exit 1
fi

action_count=$(awk '
    /^[[:space:]]*(-[[:space:]]+)?uses:[[:space:]]+/ {
        value = $0
        sub(/^[[:space:]]*(-[[:space:]]+)?uses:[[:space:]]+/, "", value)
        sub(/[[:space:]#].*$/, "", value)

        if (value ~ /^\.\// || value ~ /^docker:\/\//) {
            next
        }

        count++
        separator = index(value, "@")
        ref = separator == 0 ? "" : substr(value, separator + 1)
        if (separator == 0 || length(ref) != 40 || ref ~ /[^0-9a-f]/) {
            printf "%s:%d: external action must use a full lowercase commit SHA: %s\n", \
                FILENAME, FNR, value > "/dev/stderr"
            invalid = 1
        }
    }
    END {
        if (count == 0) {
            print "No external workflow actions were found" > "/dev/stderr"
            exit 1
        }
        if (invalid) {
            exit 1
        }
        print count
    }
' "$@")

printf 'Workflow action pins verified: external-actions=%s\n' "$action_count"
