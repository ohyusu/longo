#!/usr/bin/env sh

set -eu

if [ "$#" -ne 1 ]; then
    echo "Usage: $0 <new-output-directory>" >&2
    exit 2
fi

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
exec bun run "$project_root/scripts/build-terminal-product-distribution.ts" "$1"
