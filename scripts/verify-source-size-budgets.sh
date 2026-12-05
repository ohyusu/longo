#!/usr/bin/env sh

set -eu

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"

# Use the same root reactor authority as the repository boundary gate.
module_paths=$(sed -n \
    's#^[[:space:]]*<module>\([^<][^<]*\)</module>[[:space:]]*$#\1#p' \
    pom.xml | LC_ALL=C sort -u)
[ -n "$module_paths" ] || { echo 'Root POM declares no reactor modules' >&2; exit 1; }
for module_path in $module_paths; do
    [ -f "$module_path/pom.xml" ] || { echo "Reactor module path has no POM: $module_path" >&2; exit 1; }
done

# Preserve the existing reviewed budgets and scope. A single process avoids
# launching wc/tr/subshells for every source unit and handles paths with spaces.
python3 - "$module_paths" <<'PY_SOURCE_BUDGETS'
from fnmatch import fnmatchcase
from pathlib import Path
import os
import stat
import sys

DEFAULT_LIMIT = 1500
LIMITS = {
    # 2026-11-18 source review: one immutable profile value; contract logic has its own owner.
    "longo-api/src/main/java/io/github/ohyusu/longo/api/profile/EffectiveProfile.java": 1815,
    # One Session transaction/admission owner; domain operations already use explicit delegates.
    "integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable/postgres/PostgresSessionAuthority.java": 1948,
    # One serialized Run interpreter; Model and Tool boundaries retain their existing owners.
    "longo-core/src/main/java/io/github/ohyusu/longo/core/interpreter/AgentLoopRunner.java": 1607,
    # Durable effect adaptation and continuation; no second causal kernel or result authority.
    "integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable/runtime/DurableAgentActionBridge.java": 1508,
    # One Java wire contract; AppProtocolSchema derives all client shapes from this authority.
    "product/longo-app-server/src/main/java/io/github/ohyusu/longo/appserver/protocol/AppProtocol.java": 4225,
    # Protocol routing and connection lifecycle; workspace, Run and Session authorities are delegated.
    "product/longo-app-server/src/main/java/io/github/ohyusu/longo/appserver/runtime/AppServerRuntime.java": 2259,
    "product/longo-code/src/main/java/io/github/ohyusu/longo/code/workspace/WorkspaceTools.java": 1979,
    "product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/LongoCodeProductHost.java": 1605,
    "product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/session/ProductSessionStore.java": 2747,
    "product/clients/typescript/src/client.ts": 5992,
    "product/clients/desktop/main/index.ts": 3948,
    "product/clients/web/src/projection/app-projection-controller.ts": 3842,
    "product/clients/web/src/app/bootstrap/create-app-runtime.ts": 3158,
    "product/clients/web/src/product/shell/workbench.tsx": 2889,
    "product/clients/terminal/src/product-distribution-smoke.ts": 2711,
    "product/clients/web/src/product/review/review-panel.tsx": 1937,
}
PATTERNS = ("*/src/main/*.java", "product/clients/*/src/*.ts",
            "product/clients/*/src/*.tsx", "product/clients/desktop/main/*.ts")


def fail_walk(error):
    raise error


def excluded(path):
    return (path.name in {"target", "node_modules", ".git", "dist", ".app-client", ".app-client-cache", ".app-client-prepare.lock"}
            or path.name.startswith(".app-client-stage-")
            or path.as_posix().startswith("product/clients/desktop/release"))


failed = False
roots = [*sys.argv[1].splitlines(), "product/clients", "testing/fixtures", "evals"]
for root in dict.fromkeys(roots):
    path = Path(root)
    if not stat.S_ISDIR(path.lstat().st_mode):
        raise SystemExit("Source budget root is not a directory: " + root)
    for directory, dirs, files in os.walk(path, onerror=fail_walk):
        base = Path(directory)
        dirs[:] = sorted(name for name in dirs if not excluded(base / name))
        for name in sorted(files):
            source = base / name
            relative = source.as_posix()
            if excluded(source) or not any(fnmatchcase(relative, pattern) for pattern in PATTERNS):
                continue
            if not stat.S_ISREG(source.lstat().st_mode):
                continue
            with source.open("rb") as stream:
                # Match the existing wc -l budget semantics exactly.
                lines = sum(chunk.count(b"\n") for chunk in iter(lambda: stream.read(65536), b""))
            limit = LIMITS.get(relative, DEFAULT_LIMIT)
            if lines > limit:
                print(f"Source size budget exceeded: {relative} has {lines} lines; limit is {limit}",
                      file=sys.stderr)
                failed = True
if failed:
    raise SystemExit(1)
PY_SOURCE_BUDGETS

printf '%s\n' 'Source size budgets verified: new production units stay at or below 1500 lines and existing exceptions cannot grow'