#!/usr/bin/env python3
"""Reject unsupported protocol spellings in current release sources."""

from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parent.parent
# Untracked local research and build/review evidence are not release inputs.
# Tracked files, including accidentally staged research, are always checked.
LOCAL_DIRECTORIES = (
    "docs/research/", "docs/greenfield/", "testing/review-probes/", "logs/", "out/",
)
EFFECT_REJECTION_TEST = (
    "integrations/compileflow/longo-durable/src/test/java/"
    "io/github/ohyusu/longo/durable/runtime/DurableAgentProcessTest.java"
)
CHECK_SCRIPT = "scripts/verify-current-protocol.py"
CHECK_TEST = "scripts/tests/test_current_protocol.py"
FORBIDDEN = {
    b"__cf_effect_id": frozenset((EFFECT_REJECTION_TEST, CHECK_SCRIPT, CHECK_TEST)),
    b"io.github.ohyusu.longo.harness.session.CommandReceipt": frozenset((CHECK_SCRIPT, CHECK_TEST)),
    b"io.github.ohyusu.longo.harness.session.CommandKind": frozenset((CHECK_SCRIPT, CHECK_TEST)),
    b"SESSION_CLOSED": frozenset((CHECK_SCRIPT, CHECK_TEST)),
    b"cfa.child-adoption/2": frozenset((
        CHECK_SCRIPT, CHECK_TEST,
        "longo-protocol/src/test/java/io/github/ohyusu/longo/protocol/decode/ChildAdoptionPositionTest.java",
        "longo-protocol/src/test/java/io/github/ohyusu/longo/protocol/decode/ManagedChildProfileContractTest.java",
    )),
    b"compileflow-agent.prepared-call/v2": frozenset((
        CHECK_SCRIPT, CHECK_TEST,
        "longo-protocol/src/test/java/io/github/ohyusu/longo/protocol/decode/WorkspaceProfileContractTest.java",
        "integrations/compileflow/longo-durable/src/test/java/io/github/ohyusu/longo/durable/material/PreparedWorkspaceMaterialTest.java",
    )),
    b"compileflow-agent.prepared-call-view/v2": frozenset((
        CHECK_SCRIPT, CHECK_TEST,
        "longo-protocol/src/test/java/io/github/ohyusu/longo/protocol/decode/WorkspacePreparedViewContractTest.java",
        "product/clients/typescript/test/session-client.test.ts",
    )),
    b"compileflow-agent.management-command-receipt/v2": frozenset((
        CHECK_SCRIPT, CHECK_TEST,
        "longo-protocol/src/test/java/io/github/ohyusu/longo/protocol/management/ExecutionManagementCodecTest.java",
    )),
    b"PreparedWorkspaceViewReaderV2": frozenset((
        CHECK_SCRIPT, CHECK_TEST,
    )),
    b"UnsupportedReceiptVersionException": frozenset((
        CHECK_SCRIPT, CHECK_TEST,
    )),
    b"UNSUPPORTED_MANAGEMENT_RECEIPT_VERSION": frozenset((
        CHECK_SCRIPT, CHECK_TEST,
    )),
    b"LEGACY_RAW": frozenset((
        CHECK_SCRIPT, CHECK_TEST,
        "testing/conformance/longo-durable-conformance/src/test/java/"
        "io/github/ohyusu/longo/durable/conformance/AuthenticatedMaterialStorageConformanceTest.java",
    )),
}


def git_paths(root, *options):
    result = subprocess.run(["git", "ls-files", "-z", *options], cwd=root, check=True, stdout=subprocess.PIPE)
    return set(filter(None, result.stdout.decode("utf-8").split("\0")))


def local_path(name):
    return name.startswith(LOCAL_DIRECTORIES) or any(
        part.startswith(".") and part not in {".github", ".mvn", ".storybook"}
        for part in name.split("/")[:-1]
    )


def release_paths(root):
    tracked = git_paths(root, "--cached")
    excluded = [f":(exclude,glob){directory}**" for directory in LOCAL_DIRECTORIES]
    added = git_paths(root, "--others", "--exclude-standard", "--", ".", *excluded)
    return sorted(tracked | {name for name in added if not local_path(name)})


def violations(root):
    for name in release_paths(root):
        path = root / name
        if not path.is_file() or path.is_symlink():
            continue
        if local_path(name):
            yield f"{name}: local development or review material is not a release source"
            continue
        data = path.read_bytes()
        for term, allowed in FORBIDDEN.items():
            if name not in allowed and term in data:
                yield f"{name}: unsupported protocol spelling {term.decode('ascii')}"


def main():
    errors = list(violations(ROOT))
    if errors:
        raise SystemExit("\n".join(errors))
    print("Current protocol source boundary verified")


if __name__ == "__main__":
    main()
