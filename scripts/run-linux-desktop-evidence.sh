#!/usr/bin/env bash
set -euo pipefail

case "${1:-}" in
    package:dir|package:linux) ;;
    *) echo "Expected the Desktop package:dir or package:linux command" >&2; exit 2 ;;
esac

desktop_root=$(pwd -P)
# AppArmor attachment paths are patterns. Accept only literal path characters.
if [[ ! $desktop_root =~ ^/[a-zA-Z0-9_./-]+$ ]]; then
    echo "Unsupported Desktop runner checkout path: $desktop_root" >&2
    exit 1
fi
case "$(uname -m)" in
    x86_64) unpacked=linux-unpacked ;;
    aarch64) unpacked=linux-arm64-unpacked ;;
    *) echo "Unsupported Linux Desktop runner architecture" >&2; exit 1 ;;
esac

profile() {
    cat <<EOF
abi <abi/4.0>,
profile longo-desktop-ci "$desktop_root/release/$unpacked/longo-code" flags=(unconfined) {
    userns,
}
EOF
}

# Ubuntu restricts user namespaces for unprofiled applications. Authorize
# this job's packaged Electron executable for its native Chromium sandbox.
profile | sudo apparmor_parser --add
cleanup() {
    local status=$?
    profile | sudo apparmor_parser --remove || status=1
    exit "$status"
}
trap cleanup EXIT
xvfb-run --auto-servernum bun run "$1"
