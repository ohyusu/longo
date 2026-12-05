#!/usr/bin/env python3
"""Stage and finalize an immutable-source Product Host OCI probe."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import stat
import sys
from pathlib import Path
from typing import Any

from polybench_evaluator import (
    EvaluationError,
    inside,
    load_json,
    sha256_file,
    utc_now,
    write_result,
)
from polybench_workspace import WORKSPACE_BYTE_LIMIT, WORKSPACE_FILE_LIMIT


STAGE_EVIDENCE = "compileflow-real-product-probe-stage-v1"
PRODUCT_PROBE = "compileflow-real-oci-product-v2"


def _absolute_new_path(path: Path, where: str) -> Path:
    if not path.is_absolute():
        raise EvaluationError(f"{where} must be absolute")
    parent = path.parent.resolve(strict=True)
    result = parent / path.name
    if result.exists() or result.is_symlink():
        raise EvaluationError(f"{where} already exists; refusing overwrite: {result}")
    return result


def _source_directory(path: Path, where: str) -> Path:
    absolute = path.absolute()
    if absolute.is_symlink():
        raise EvaluationError(f"{where} must not be a symbolic link")
    result = absolute.resolve(strict=True)
    if not result.is_dir():
        raise EvaluationError(f"{where} must be an existing directory")
    return result


def _regular_json(path: Path, where: str) -> tuple[dict[str, Any], str, Path]:
    absolute = path.absolute()
    if absolute.is_symlink():
        raise EvaluationError(f"{where} must not be a symbolic link")
    resolved = absolute.resolve(strict=True)
    mode = resolved.stat(follow_symlinks=False).st_mode
    if not stat.S_ISREG(mode) or resolved.stat().st_size <= 0:
        raise EvaluationError(f"{where} must be a non-empty regular file")
    value, digest = load_json(resolved)
    if not isinstance(value, dict):
        raise EvaluationError(f"{where} must contain a JSON object")
    return value, digest, resolved


def _update_entry(
    digest: Any,
    kind: bytes,
    mode: int,
    name: bytes,
    size: int,
) -> None:
    digest.update(kind)
    digest.update(mode.to_bytes(4, "big"))
    digest.update(len(name).to_bytes(4, "big"))
    digest.update(name)
    digest.update(size.to_bytes(8, "big"))


def snapshot_tree(root: Path, *, allow_symlinks: bool) -> dict[str, Any]:
    """Hash names, entry kinds, modes, link targets and regular-file bytes."""
    root = _source_directory(root, "snapshot root")
    digest = hashlib.sha256()
    entries = 0
    regular_files = 0
    total = 0
    paths = sorted(root.rglob("*"), key=lambda item: item.relative_to(root).as_posix())
    for path in paths:
        relative = path.relative_to(root).as_posix()
        encoded_name = relative.encode("utf-8")
        metadata = path.lstat()
        mode = stat.S_IMODE(metadata.st_mode)
        entries += 1
        if entries > WORKSPACE_FILE_LIMIT:
            raise EvaluationError("probe tree exceeds the entry bound")
        if stat.S_ISLNK(metadata.st_mode):
            if not allow_symlinks:
                raise EvaluationError(
                    f"symbolic links are not allowed in this probe tree: {relative}"
                )
            target = os.readlink(path)
            target_path = Path(target)
            if target_path.is_absolute():
                raise EvaluationError(
                    f"absolute symbolic links are not portable probe inputs: {relative}"
                )
            resolved_target = (path.parent / target_path).resolve(strict=True)
            if not inside(resolved_target, root):
                raise EvaluationError(
                    f"symbolic link escapes the immutable source tree: {relative}"
                )
            value = target.encode("utf-8")
            _update_entry(digest, b"L", mode, encoded_name, len(value))
            digest.update(value)
        elif stat.S_ISDIR(metadata.st_mode):
            _update_entry(digest, b"D", mode, encoded_name, 0)
        elif stat.S_ISREG(metadata.st_mode):
            size = metadata.st_size
            if size < 0 or total + size > WORKSPACE_BYTE_LIMIT:
                raise EvaluationError("probe tree exceeds the byte bound")
            total += size
            regular_files += 1
            _update_entry(digest, b"F", mode, encoded_name, size)
            with path.open("rb") as stream:
                while chunk := stream.read(1024 * 1024):
                    digest.update(chunk)
        else:
            raise EvaluationError(f"unsupported probe tree entry: {relative}")
    return {
        "treeSha256": digest.hexdigest(),
        "entries": entries,
        "regularFiles": regular_files,
        "bytes": total,
    }


def _same_snapshot(actual: dict[str, Any], expected: Any, where: str) -> None:
    if actual != expected:
        raise EvaluationError(f"{where} changed after immutable probe staging")


def stage(arguments: argparse.Namespace) -> dict[str, Any]:
    workspace = _source_directory(arguments.workspace, "--workspace")
    artifacts = _source_directory(arguments.artifacts, "--artifacts")
    destination = _absolute_new_path(arguments.destination, "--destination")
    manifest = _absolute_new_path(arguments.manifest, "--manifest")
    final_output = _absolute_new_path(arguments.final_output, "--final-output")
    if inside(workspace, artifacts) or inside(artifacts, workspace):
        raise EvaluationError("--workspace and --artifacts must not overlap")
    if inside(destination, workspace) or inside(destination, artifacts):
        raise EvaluationError("--destination must remain outside both source trees")
    if inside(manifest, workspace) or inside(manifest, artifacts):
        raise EvaluationError("--manifest must remain outside both source trees")
    if inside(final_output, workspace) or inside(final_output, artifacts):
        raise EvaluationError("--final-output must remain outside both source trees")
    if final_output == destination or inside(final_output, destination):
        raise EvaluationError("--final-output must remain outside the disposable tree")
    if final_output == manifest:
        raise EvaluationError("--final-output and --manifest must be different paths")

    source_workspace = snapshot_tree(workspace, allow_symlinks=True)
    source_artifacts = snapshot_tree(artifacts, allow_symlinks=False)
    destination.mkdir(mode=0o700)
    staged_workspace = destination / "workspace"
    staged_artifacts = destination / "artifacts"
    shutil.copytree(workspace, staged_workspace, symlinks=True, copy_function=shutil.copy2)
    shutil.copytree(artifacts, staged_artifacts, symlinks=True, copy_function=shutil.copy2)
    copied_workspace = snapshot_tree(staged_workspace, allow_symlinks=True)
    copied_artifacts = snapshot_tree(staged_artifacts, allow_symlinks=False)
    _same_snapshot(copied_workspace, source_workspace, "staged workspace")
    _same_snapshot(copied_artifacts, source_artifacts, "staged artifacts")

    result = {
        "schemaVersion": 1,
        "evidence": STAGE_EVIDENCE,
        "stageRevision": sha256_file(Path(__file__)),
        "recordedAt": utc_now(),
        "sourceWorkspace": {"path": str(workspace), **source_workspace},
        "sourceArtifacts": {"path": str(artifacts), **source_artifacts},
        "disposableWorkspace": {"path": str(staged_workspace), **copied_workspace},
        "disposableArtifacts": {"path": str(staged_artifacts), **copied_artifacts},
        "finalOutput": str(final_output),
        "sourcePreservationPending": True,
        "taskSuccessEvaluated": False,
        "modelResults": 0,
    }
    write_result(manifest, result)
    return result


def _manifest(arguments: argparse.Namespace) -> tuple[dict[str, Any], str]:
    manifest, digest, _ = _regular_json(arguments.manifest, "--manifest")
    if manifest.get("schemaVersion") != 1 or manifest.get("evidence") != STAGE_EVIDENCE:
        raise EvaluationError("--manifest is not Product Host staging evidence")
    if manifest.get("stageRevision") != sha256_file(Path(__file__)):
        raise EvaluationError("--manifest was produced by a different staging revision")
    if manifest.get("taskSuccessEvaluated") is not False or manifest.get("modelResults") != 0:
        raise EvaluationError("--manifest invented task or model evidence")
    return manifest, digest


def _recorded_tree(value: Any, where: str, *, allow_symlinks: bool) -> tuple[Path, dict[str, Any]]:
    if not isinstance(value, dict):
        raise EvaluationError(f"{where} must be an object")
    path_value = value.get("path")
    if not isinstance(path_value, str) or not path_value.startswith("/"):
        raise EvaluationError(f"{where}.path must be absolute")
    path = _source_directory(Path(path_value), f"{where}.path")
    expected = {
        name: value.get(name)
        for name in ("treeSha256", "entries", "regularFiles", "bytes")
    }
    actual = snapshot_tree(path, allow_symlinks=allow_symlinks)
    return path, {"expected": expected, "actual": actual}


def verify_sources(arguments: argparse.Namespace) -> dict[str, Any]:
    manifest, manifest_digest = _manifest(arguments)
    _, workspace = _recorded_tree(
        manifest.get("sourceWorkspace"), "sourceWorkspace", allow_symlinks=True
    )
    _, artifacts = _recorded_tree(
        manifest.get("sourceArtifacts"), "sourceArtifacts", allow_symlinks=False
    )
    _same_snapshot(workspace["actual"], workspace["expected"], "source workspace")
    _same_snapshot(artifacts["actual"], artifacts["expected"], "source artifacts")
    return {
        "manifestSha256": manifest_digest,
        "sourceWorkspaceUnchanged": True,
        "sourceArtifactsUnchanged": True,
        "taskSuccessEvaluated": False,
        "modelResults": 0,
    }


def finalize(arguments: argparse.Namespace) -> dict[str, Any]:
    manifest, manifest_digest = _manifest(arguments)
    preservation = verify_sources(arguments)
    staged_workspace_path, staged_workspace = _recorded_tree(
        manifest.get("disposableWorkspace"),
        "disposableWorkspace",
        allow_symlinks=True,
    )
    staged_artifacts_path, staged_artifacts = _recorded_tree(
        manifest.get("disposableArtifacts"),
        "disposableArtifacts",
        allow_symlinks=False,
    )
    raw, raw_digest, _ = _regular_json(arguments.raw, "--raw")
    required = {
        "schemaVersion": 1,
        "probe": PRODUCT_PROBE,
        "runtimeTermination": "COMPLETED",
        "productStatus": "ANSWERED",
        "productReasonCode": "code.answered",
        "providerCredentialForwarded": False,
        "workspaceChangesPresent": False,
        "gitTrackedProductChangesPresent": False,
        "taskSuccessEvaluated": False,
        "modelResults": 0,
    }
    for name, expected in required.items():
        if raw.get(name) != expected:
            raise EvaluationError(f"--raw.{name} is not the fixed infrastructure result")
    if "probeIsolation" in raw:
        raise EvaluationError("--raw must not pre-populate probeIsolation")
    output = _absolute_new_path(arguments.output, "--output")
    if str(output) != manifest.get("finalOutput"):
        raise EvaluationError("--output does not match the path bound during staging")
    forbidden_outputs = (
        staged_workspace_path,
        staged_artifacts_path,
        Path(manifest["sourceWorkspace"]["path"]),
        Path(manifest["sourceArtifacts"]["path"]),
    )
    if any(output == root or inside(output, root) for root in forbidden_outputs):
        raise EvaluationError("--output must remain outside source and disposable trees")
    raw["probeIsolation"] = {
        "stager": STAGE_EVIDENCE,
        "stageRevision": manifest["stageRevision"],
        "stageManifestSha256": manifest_digest,
        "rawProductResultSha256": raw_digest,
        "finalizedAt": utc_now(),
        "sourceWorkspace": manifest["sourceWorkspace"],
        "sourceArtifacts": manifest["sourceArtifacts"],
        "sourceWorkspaceUnchanged": preservation["sourceWorkspaceUnchanged"],
        "sourceArtifactsUnchanged": preservation["sourceArtifactsUnchanged"],
        "disposableWorkspace": {
            "path": str(staged_workspace_path),
            "before": staged_workspace["expected"],
            "after": staged_workspace["actual"],
            "mutatedDuringProbe": staged_workspace["actual"] != staged_workspace["expected"],
        },
        "disposableArtifacts": {
            "path": str(staged_artifacts_path),
            "before": staged_artifacts["expected"],
            "after": staged_artifacts["actual"],
            "mutatedDuringProbe": staged_artifacts["actual"] != staged_artifacts["expected"],
        },
        "runnerCreatesOrManagesVm": False,
        "evidenceAdmissionRequiresVm": False,
        "containerEngineSuppliedExternally": True,
    }
    write_result(output, raw)
    return raw


def parser() -> argparse.ArgumentParser:
    result = argparse.ArgumentParser(description=__doc__)
    commands = result.add_subparsers(dest="command", required=True)
    stage_parser = commands.add_parser("stage")
    stage_parser.add_argument("--workspace", required=True, type=Path)
    stage_parser.add_argument("--artifacts", required=True, type=Path)
    stage_parser.add_argument("--destination", required=True, type=Path)
    stage_parser.add_argument("--manifest", required=True, type=Path)
    stage_parser.add_argument("--final-output", required=True, type=Path)
    verify_parser = commands.add_parser("verify-sources")
    verify_parser.add_argument("--manifest", required=True, type=Path)
    finalize_parser = commands.add_parser("finalize")
    finalize_parser.add_argument("--manifest", required=True, type=Path)
    finalize_parser.add_argument("--raw", required=True, type=Path)
    finalize_parser.add_argument("--output", required=True, type=Path)
    return result


def main() -> int:
    arguments = parser().parse_args()
    try:
        if arguments.command == "stage":
            result = stage(arguments)
        elif arguments.command == "verify-sources":
            result = verify_sources(arguments)
        else:
            result = finalize(arguments)
        print(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True))
        return 0
    except (EvaluationError, OSError, shutil.Error) as error:
        print(f"polybench-product-probe-stage: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
