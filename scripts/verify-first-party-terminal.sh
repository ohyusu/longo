#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
terminal_root=$project_root/product/clients/terminal

if ! command -v bun >/dev/null 2>&1; then
    echo "Bun 1.3.14 is required to verify the first-party terminal" >&2
    exit 1
fi
if [ "$(bun --version)" != "1.3.14" ]; then
    echo "Bun 1.3.14 is required; received $(bun --version)" >&2
    exit 1
fi
if [ ! -x "$project_root/mvnw" ]; then
    echo "The repository Maven wrapper is required for the terminal cross-language gate" >&2
    exit 1
fi

cd "$terminal_root"
bun run prepare:client
bun run check
# OpenTUI owns process-global TreeSitter resources. Bun 1.3.14 may tear them
# down concurrently across test files and crash after otherwise-passing tests.
bun run test
bun run build:standalone

help_output=$(./dist/longo --help)
case "$help_output" in
    *"longo code [options]"*) ;;
    *) echo "Standalone terminal help smoke failed" >&2; exit 1 ;;
esac
if non_tty_output=$(./dist/longo --runtime-command false 2>&1); then
    echo "Standalone terminal unexpectedly accepted a non-TTY" >&2
    exit 1
fi
case "$non_tty_output" in
    *"requires an interactive TTY"*) ;;
    *) echo "Standalone terminal non-TTY failure was not actionable" >&2; exit 1 ;;
esac

cd "$project_root"
# Build the exact current test classpath; Java owns the protocol process
# lifetime instead of Maven's exec plugin.
"$project_root/mvnw" -B -ntp -pl :longo-app-server -am -DskipTests install
classpath_file=$(mktemp "${TMPDIR:-/tmp}/longo-terminal-cp.XXXXXX")
trap 'rm -f "$classpath_file"' EXIT HUP INT TERM
"$project_root/mvnw" -B -ntp -q -pl :longo-app-server \
    -DincludeScope=test -Dmdep.outputFile="$classpath_file" \
    org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath
app_server_classpath="$project_root/product/longo-app-server/target/test-classes:$project_root/product/longo-app-server/target/classes:$(cat "$classpath_file")"
LONGO_TERMINAL_CROSS_LANGUAGE=1 \
    LONGO_APP_SERVER_CLASSPATH="$app_server_classpath" \
    bun test ./product/clients/terminal/test/cross-language.test.ts

cd "$terminal_root"
bun run verify:renderer-budget

printf '%s\n' 'First-party terminal verified: unit=passed cross-language=5 standalone=yes sequential-tasks=yes exact-multiline-wire=yes exact-approval-inspection=yes runtime-session-grants=yes grant-list-revoke=yes auto-approval-receipts=yes runtime-delivery-evidence=yes artifact-evidence=yes committed-transcript-recovery=yes explicit-interrupted-recovery=yes parent-closed-lineage=yes historical-turn-fork=yes current-profile-fork=yes renderer-budget=yes onboarding=yes doctor=yes keychain-contract=yes'
