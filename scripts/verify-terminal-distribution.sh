#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
verification_root=$(mktemp -d "${TMPDIR:-/tmp}/compileflow-distribution-verify.XXXXXX")
bundle=$verification_root/longo-code
workspace=$verification_root/workspace
trap 'rm -rf "$verification_root"' EXIT HUP INT TERM

mkdir -p "$workspace"
sh "$project_root/scripts/build-terminal-distribution-smoke.sh" "$bundle"

cd "$bundle"
shasum -a 256 -c SHA256SUMS >/dev/null
env -i TERM=xterm-256color PATH=/usr/bin:/bin \
    "$bundle/longo" --help >/dev/null

cd "$project_root/product/clients/terminal"
LONGO_BUNDLED_RUNTIME="$bundle/runtime/bin/longo-app-server" \
    bun run verify:distribution-budget

cd "$project_root"
LONGO_BUNDLED_RUNTIME="$bundle/runtime/bin/longo-app-server" \
LONGO_GOLDEN_JAVAC="$JAVA_HOME/bin/javac" \
LONGO_TERMINAL_CROSS_LANGUAGE=1 \
    bun test product/clients/terminal/test/cross-language.test.ts
env -i PATH=/usr/bin:/bin \
    "$bundle/runtime/bin/longo-app-server" </dev/null >/dev/null

bundle_bytes=$(du -sk "$bundle" | awk '{ print $1 * 1024 }')
jre_bytes=$(du -sk "$bundle/runtime/jre" | awk '{ print $1 * 1024 }')
printf 'Terminal distribution verified without user Java/Node/Bun: bundle_bytes=%s jre_bytes=%s\n' \
    "$bundle_bytes" "$jre_bytes"
