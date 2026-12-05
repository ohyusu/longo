#!/bin/sh
set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)

node_major=$(node -p "Number(process.versions.node.split('.')[0])")
if [ "$node_major" -lt 20 ]; then
  echo "MCP 2026 conformance requires Node.js 20 or newer (found $(node --version))" >&2
  exit 1
fi

exec "$project_root/mvnw" -B -ntp -Pmcp-conformance \
  -pl :longo-mcp-conformance -am verify
