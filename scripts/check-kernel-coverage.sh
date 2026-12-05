#!/usr/bin/env sh

set -eu

coverage_report=${1:-testing/longo-testkit/target/site/jacoco-aggregate/jacoco.csv}
minimum_line=${LONGO_MIN_LINE_COVERAGE:-80}
minimum_branch=${LONGO_MIN_BRANCH_COVERAGE:-70}

if [ ! -s "$coverage_report" ]; then
    echo "Kernel coverage report is missing: $coverage_report" >&2
    exit 1
fi

awk -F, -v minimum_line="$minimum_line" -v minimum_branch="$minimum_branch" '
    NR > 1 {
        instruction_missed += $4
        instruction_covered += $5
        branch_missed += $6
        branch_covered += $7
        line_missed += $8
        line_covered += $9
    }
    END {
        if (line_missed + line_covered == 0 ||
                branch_missed + branch_covered == 0) {
            print "Kernel coverage report contains no executable data" > "/dev/stderr"
            exit 1
        }

        line_ratio = 100 * line_covered / (line_missed + line_covered)
        branch_ratio = 100 * branch_covered / (branch_missed + branch_covered)
        printf "Kernel coverage: %.1f%% lines, %.1f%% branches\n", \
                line_ratio, branch_ratio

        if (line_ratio + 0.000001 < minimum_line ||
                branch_ratio + 0.000001 < minimum_branch) {
            printf "Required minimum: %.1f%% lines, %.1f%% branches\n", \
                    minimum_line, minimum_branch > "/dev/stderr"
            exit 1
        }
    }
' "$coverage_report"
