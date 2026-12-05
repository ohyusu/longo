#!/usr/bin/env python3
"""Synthetic docker/podman argv surface for the PolyBench evaluator gate."""

from __future__ import annotations

import json
import os
import shutil
import sys
from pathlib import Path


CID = "a" * 64


def main() -> int:
    root_value = os.environ.get("LONGO_FAKE_OCI_ROOT")
    if not root_value:
        print("LONGO_FAKE_OCI_ROOT is required", file=sys.stderr)
        return 91
    root = Path(root_value)
    root.mkdir(parents=True, exist_ok=True)
    argv = sys.argv[1:]
    with (root / "argv.jsonl").open("a", encoding="utf-8") as stream:
        stream.write(json.dumps({
            "argv": argv,
            "environmentNames": sorted(os.environ),
            "providerSecretVisible": "OPENAI_API_KEY" in os.environ,
        }, sort_keys=True) + "\n")
    mode = os.environ.get("LONGO_FAKE_OCI_MODE", "pass")
    if not argv:
        return 2
    if argv[0] == "pull":
        return 0
    if argv[0] == "version":
        print(json.dumps({
            "Client": {"Version": "fake-1"},
            "Server": {"Version": "fake-1", "Platform": "linux/amd64"},
        }, sort_keys=True))
        return 0
    if len(argv) == 5 and argv[:2] == ["image", "inspect"] and argv[3:] == ["--format", "{{.Id}}"]:
        image, separator, digest = argv[2].rpartition("@sha256:")
        if not image or not separator or len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
            return 2
        print("sha256:" + "b" * 64)
        return 0
    if argv[0] == "create":
        print(CID)
        return 0
    if argv[0] == "start":
        return 0
    if argv[0] == "cp":
        if len(argv) == 3 and argv[1].endswith(":/testbed/."):
            destination = Path(argv[2])
            destination.mkdir(parents=True, exist_ok=True)
            source = os.environ.get("LONGO_FAKE_OCI_WORKSPACE_SOURCE")
            if source:
                shutil.copytree(source, destination, dirs_exist_ok=True, symlinks=True)
            else:
                (destination / ".git").mkdir(exist_ok=True)
                (destination / ".git" / "HEAD").write_text(
                    "ref: refs/heads/main\n", encoding="utf-8"
                )
                (destination / "Main.java").write_text(
                    "final class Main {}\n", encoding="utf-8"
                )
        elif len(argv) == 3 and argv[1].endswith(":/root/.m2/repository/."):
            destination = Path(argv[2])
            fixture = destination / "example" / "fixture" / "1.0" / "fixture-1.0.pom"
            fixture.parent.mkdir(parents=True, exist_ok=True)
            fixture.write_text("<project/>\n", encoding="utf-8")
            if mode == "cache-symlink":
                (fixture.parent / "workspace-link").symlink_to("/testbed/pom.xml")
        return 0
    if argv[0] == "rm":
        return 73 if mode == "removal-failure" else 0
    if argv[0] != "exec" or len(argv) < 3:
        return 2
    command = argv[2:]
    joined = " ".join(command)
    if command[:6] == ["git", "-C", "/testbed", "rev-parse", "--verify", "HEAD"]:
        base = os.environ.get("LONGO_FAKE_OCI_BASE_COMMIT", "1" * 40)
        print("f" * 40 if mode == "base-mismatch" else base)
        return 0
    if command[:4] == ["git", "-C", "/testbed", "reset"]:
        if mode == "canonicalization-failure":
            return 1
        (root / "base-reset").write_text("yes\n", encoding="utf-8")
        print("HEAD is now at " + os.environ.get("LONGO_FAKE_OCI_BASE_COMMIT", "1" * 40))
        return 0
    if command[:4] == ["git", "-C", "/testbed", "clean"]:
        return 0
    if command[:5] == ["git", "-C", "/testbed", "status", "--porcelain=v1"]:
        if mode == "dirty-image" and not (root / "base-reset").is_file():
            print(" M pom.xml")
        return 0
    if command[:2] == ["sh", "-c"] and "imagePreflight" not in joined:
        print("3 1")
        return 0
    if command[:4] == ["git", "-C", "/testbed", "apply"]:
        if mode == "candidate-apply-failure" and "compileflow-candidate.patch" in joined:
            return 1
        return 0
    if command[:2] == ["bash", "-lc"]:
        if mode == "build-failure-no-xml":
            print("[INFO] BUILD FAILURE")
            print("[ERROR] Could not resolve dependencies for project example:fixture:jar:1.0")
            return 0
        print("[INFO] BUILD SUCCESS")
        return 7 if mode == "nonzero-test" else 0
    if command and command[0] == "find":
        if "-delete" in command:
            return 0
        if mode == "build-failure-no-xml":
            return 0
        sys.stdout.buffer.write(b"/testbed/target/surefire-reports/TEST-fake.xml\0")
        if mode == "malformed-xml":
            sys.stdout.buffer.write(b"/testbed/target/surefire-reports/TEST-incomplete.xml\0")
        return 0
    if command[:2] == ["cat", "--"]:
        if mode == "malformed-xml" and command[-1].endswith("TEST-incomplete.xml"):
            print("<testsuite>")
            return 0
        preserved = "".join(
            f'<testcase classname="example.TargetTest" name="{name}">'
            + ("<skipped/>" if mode == "skipped-pass-to-pass" else "")
            + "</testcase>"
            for name in ("alreadyWorks", "keepsBehavior")
        ) if mode != "missing-pass-to-pass" else ""
        target = "fixesIssue"
        failure = "<failure message=\"still broken\"/>" if mode == "unresolved" else ""
        print(
            "<testsuite tests=\"3\">"
            f"<testcase classname=\"example.TargetTest\" name=\"{target}\">{failure}</testcase>"
            f"{preserved}"
            "</testsuite>"
        )
        return 0
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
