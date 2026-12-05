#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
client_root=$project_root/product/clients/typescript

if ! command -v npx >/dev/null 2>&1; then
    echo "npx is required to run the pinned TypeScript app client gate" >&2
    exit 1
fi

bun_1_3_14() {
    npx --yes bun@1.3.14 "$@"
}

cd "$client_root"
bun_1_3_14 install --frozen-lockfile --ignore-scripts \
    --registry=https://registry.npmjs.org
bun_1_3_14 run check
bun_1_3_14 test
python3 "$project_root/scripts/verify-typescript-package.py"

printf 'TypeScript app client verified: bun=%s check=passed tests=passed build=dist/index.js\n' \
    "$(bun_1_3_14 --version)"
