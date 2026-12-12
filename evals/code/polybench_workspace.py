#!/usr/bin/env python3
"""Prepare one host Agent workspace from a frozen SWE-PolyBench task image."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import stat
import sys
import time
import uuid
from pathlib import Path
from typing import Any

from process_lifecycle import source_revision
from polybench_evaluator import (
    EvaluationError,
    FROZEN_MAVEN_SETTINGS,
    FROZEN_HYDRATED_MAVEN_SETTINGS,
    HEX_40,
    HEX_64,
    command_summary,
    control_environment,
    engine_identity,
    inside,
    load_contract,
    cleanup_container,
    run_process,
    runtime_family,
    runtime_path,
    sha256_bytes,
    sha256_file,
    successful,
    utc_now,
    validate_resource_limits,
    validate_timeout,
    write_result,
)
from polybench_hydration_artifact import (
    HOST_STORAGE_COPY_MARGIN,
    HydrationArtifactError,
    load_hydrated_maven_cache,
)


WORKSPACE_FILE_LIMIT = 500_000
WORKSPACE_BYTE_LIMIT = 8 * 1024 * 1024 * 1024
SNAPSHOT_CHUNK_BYTES = 1024 * 1024
PREFLIGHT = re.compile(r"([0-9]+) ([0-9]+)")


def snapshot_workspace(
    root: Path,
    *,
    allow_symlinks: bool = True,
    ignored_relative_paths: frozenset[str] = frozenset(),
) -> tuple[str, int, int]:
    # Versioned identity covers entry kind, relative path, modes and bytes.
    # File owners and volatile timestamps deliberately do not affect replay.
    digest = hashlib.sha256(b"polybench-workspace-v2\0")
    digest.update(stat.S_IMODE(root.stat().st_mode).to_bytes(2, "big"))
    files = 0
    total = 0
    for path in sorted(root.rglob("*"), key=lambda item: item.relative_to(root).as_posix()):
        relative = path.relative_to(root).as_posix()
        if relative in ignored_relative_paths:
            continue
        if path.is_symlink():
            if not allow_symlinks:
                raise EvaluationError(
                    f"symbolic links are not allowed in this snapshot: {relative}"
                )
            kind = b"L"
            value = os.readlink(path).encode("utf-8")
        elif path.is_file():
            mode = path.stat(follow_symlinks=False).st_mode
            if not stat.S_ISREG(mode):
                raise EvaluationError(f"unsupported workspace entry: {relative}")
            kind = b"F"
            size = path.stat(follow_symlinks=False).st_size
            if size < 0 or total + size > WORKSPACE_BYTE_LIMIT:
                raise EvaluationError("copied workspace exceeds the byte bound")
        elif path.is_dir():
            kind = b"D"
            value = b""
        else:
            raise EvaluationError(f"unsupported workspace entry: {relative}")
        files += int(kind != b"D")
        total += size if kind == b"F" else len(value)
        if files > WORKSPACE_FILE_LIMIT or total > WORKSPACE_BYTE_LIMIT:
            raise EvaluationError("copied workspace exceeds the file or byte bound")
        name = relative.encode("utf-8")
        digest.update(kind)
        digest.update(stat.S_IMODE(path.lstat().st_mode).to_bytes(2, "big"))
        digest.update(len(name).to_bytes(4, "big"))
        digest.update(name)
        if kind == b"F":
            digest.update(size.to_bytes(8, "big"))
            with path.open("rb") as stream:
                while chunk := stream.read(SNAPSHOT_CHUNK_BYTES):
                    digest.update(chunk)
        else:
            digest.update(len(value).to_bytes(8, "big"))
            digest.update(value)
    return digest.hexdigest(), files, total


def _local_image_id(stdout: str) -> str:
    value = stdout.strip()
    if value.startswith("sha256:"):
        value = value.removeprefix("sha256:")
    if HEX_64.fullmatch(value) is None:
        raise EvaluationError("local task image inspect returned an invalid image id")
    return value


def prepare(arguments: argparse.Namespace) -> tuple[dict[str, Any], bool]:
    validate_timeout(arguments.engine_timeout, 1, 1800, "--engine-timeout")
    validate_resource_limits(arguments.cpus, arguments.memory, arguments.pids)
    materialized = arguments.materialized.resolve(strict=True)
    metadata, verifier, metadata_digest, task_digest = load_contract(
        materialized,
        arguments.task,
    )
    try:
        hydrated_repository, hydration = load_hydrated_maven_cache(
            getattr(arguments, "hydrated_maven_cache", None),
            materialized,
            metadata,
            verifier,
            metadata_digest,
            task_digest,
        )
    except HydrationArtifactError as error:
        raise EvaluationError(str(error)) from error
    maven_settings_bytes = (
        FROZEN_HYDRATED_MAVEN_SETTINGS
        if hydration is not None
        else FROZEN_MAVEN_SETTINGS
    )
    runtime = runtime_path(arguments.runtime, materialized)
    environment = control_environment()
    output = arguments.output.absolute()
    if output.exists():
        raise EvaluationError(f"output already exists; refusing overwrite: {output}")
    if not output.parent.is_dir():
        raise EvaluationError("--output parent must already exist")
    if inside(output.parent.resolve() / output.name, materialized):
        raise EvaluationError("--output must remain outside the materialized corpus")
    output.mkdir(mode=0o700)
    workspace = output / "workspace"
    workspace.mkdir(mode=0o700)
    agent_artifacts = output / "agent-artifacts"
    command_home = agent_artifacts / "execution-home"
    maven_repository = command_home / ".m2" / "repository"
    maven_repository.mkdir(parents=True, mode=0o700)

    image = verifier["image"]
    run_id = str(uuid.uuid4())
    name = f"longo-polybench-prepare-{run_id}"
    result: dict[str, Any] = {
        "schemaVersion": 1,
        "preparer": "longo-polybench-workspace-v1",
        "preparerRevision": source_revision(Path(__file__)),
        "runId": run_id,
        "startedAt": utc_now(),
        "taskId": verifier["id"],
        "repository": verifier["repository"],
        "baseCommit": verifier["baseCommit"],
        "corpus": {
            "id": metadata["corpusId"],
            "metadataSha256": metadata_digest,
            "sourceSha256": metadata["source"]["sha256"],
            "selectedRecordsSha256": metadata["selection"]["selectedRecordsSha256"],
            "taskContractSha256": task_digest,
        },
        "image": image,
        "imageDigest": image.rsplit("@sha256:", 1)[1],
        "platform": metadata["evaluator"]["architecture"],
        "runtime": {
            "path": str(runtime),
            "family": runtime_family(arguments.runtime),
            "sha256": sha256_file(runtime),
            "controlEnvironmentNames": sorted(environment),
            "engineVersion": None,
        },
        "agentCommandEnvelope": {
            "image": image,
            "platform": metadata["evaluator"]["architecture"],
            "containerWorkspacePath": "/testbed",
            "artifactDirectoryRelativePath": "agent-artifacts",
            "homeRelativePath": "agent-artifacts/execution-home",
            "mavenSettingsRelativePath": (
                "agent-artifacts/execution-home/.m2/settings.xml"
            ),
            "network": "none",
            "providerCredentialEnvironmentForwarded": [],
        },
        "preparationIsolation": {
            "network": "none",
            "hostMounts": [],
            "rootFilesystemReadOnly": False,
            "writableRootReason": (
                "disposable overlay required to reset image-build tracked drift; "
                "no host path is mounted"
            ),
            "capabilities": "drop-all",
            "noNewPrivileges": True,
            "providerCredentialEnvironmentForwarded": [],
        },
        "hostStorage": {
            "initialFreeBytes": shutil.disk_usage(output).free,
            "copyMarginBytes": HOST_STORAGE_COPY_MARGIN,
            "preCopyFreeBytes": 0,
            "requiredPreCopyFreeBytes": 0,
        },
        "pullRequested": arguments.pull,
        "dependencyHydration": hydration,
        "imagePullCommand": None,
        "imagePreflight": None,
        "localImageId": "",
        "containerCreated": False,
        "containerId": "",
        "containerCreateCommand": None,
        "baseRevisionCheck": None,
        "baseCanonicalization": None,
        "untrackedCanonicalization": None,
        "cleanTreeCheck": None,
        "sizePreflight": None,
        "mavenCachePreflight": None,
        "copyCommand": None,
        "mavenCacheCopyCommand": None,
        "mavenCachePolicy": {
            "settingsRelativePath": (
                "agent-artifacts/execution-home/.m2/settings.xml"
            ),
            "settingsSha256": sha256_bytes(maven_settings_bytes),
            "releaseUpdatePolicy": "never",
            "pluginReleaseUpdatePolicy": "never",
            "checksumPolicy": "fail",
            "network": "none",
            "dependencyHydrationSha256": (
                hydration["evidenceSha256"] if hydration is not None else ""
            ),
            "dependencyCacheTreeSha256": (
                hydration["cacheTreeSha256"] if hydration is not None else ""
            ),
            "applied": False,
        },
        "workspace": {
            "relativePath": "workspace",
            "treeSha256": "",
            "files": 0,
            "bytes": 0,
        },
        "commandHome": {
            "relativePath": "agent-artifacts/execution-home",
            "mavenRepositoryRelativePath": (
                "agent-artifacts/execution-home/.m2/repository"
            ),
            "mavenSettingsRelativePath": (
                "agent-artifacts/execution-home/.m2/settings.xml"
            ),
            "mavenSettingsSha256": sha256_bytes(FROZEN_MAVEN_SETTINGS),
            "treeSha256": "",
            "files": 0,
            "bytes": 0,
        },
        "prepared": False,
        "cleanupVerified": False,
        "settled": False,
        "infrastructureFailure": "",
        "taskSuccessEvaluated": False,
        "modelResults": 0,
    }
    cid = ""
    create_attempted = False
    try:
        result["runtime"]["engineVersion"] = engine_identity(
            runtime,
            result["runtime"]["family"],
            environment,
            arguments.engine_timeout,
        )
        if arguments.pull:
            pulled = run_process(
                [str(runtime), "pull", "--platform", result["platform"], image],
                environment,
                arguments.engine_timeout,
            )
            result["imagePullCommand"] = command_summary(pulled)
            if not successful(pulled):
                if pulled["timedOut"]:
                    raise EvaluationError("digest-pinned task image pull timed out")
                raise EvaluationError("digest-pinned task image pull failed")
        inspected = run_process(
            [str(runtime), "image", "inspect", image, "--format", "{{.Id}}"],
            environment,
            arguments.engine_timeout,
        )
        result["imagePreflight"] = command_summary(inspected)
        if not successful(inspected):
            suffix = " after pull" if arguments.pull else "; rerun with --pull"
            raise EvaluationError(
                f"digest-pinned task image is unavailable locally{suffix}"
            )
        result["localImageId"] = _local_image_id(inspected["stdout"])
        create_attempted = True
        created = run_process(
            [
                str(runtime),
                "create",
                "--name",
                name,
                "--label",
                "io.github.ohyusu.longo.boundary=polybench-workspace",
                "--hostname",
                "compileflow-prepare",
                "--platform",
                result["platform"],
                "--pull=never",
                "--network=none",
                "--cap-drop=ALL",
                "--security-opt=no-new-privileges",
                f"--pids-limit={arguments.pids}",
                f"--memory={arguments.memory}",
                f"--cpus={arguments.cpus}",
                "--init",
                "--entrypoint",
                "sleep",
                image,
                "infinity",
            ],
            environment,
            arguments.engine_timeout,
        )
        result["containerCreateCommand"] = command_summary(created)
        create_attempted = created.get("startError") is None
        candidate_cid = created["stdout"].strip()
        if not successful(created):
            raise EvaluationError("workspace container creation failed after image preflight")
        if HEX_64.fullmatch(candidate_cid) is None:
            raise EvaluationError("workspace container creation did not return an exact id")
        cid = candidate_cid
        result["containerCreated"] = True
        result["containerId"] = cid
        started = run_process([str(runtime), "start", cid], environment, arguments.engine_timeout)
        if not successful(started):
            raise EvaluationError("workspace container failed to start")

        revision = run_process(
            [str(runtime), "exec", cid, "git", "-C", "/testbed", "rev-parse", "--verify", "HEAD"],
            environment,
            arguments.engine_timeout,
        )
        result["baseRevisionCheck"] = command_summary(revision)
        if (
            not successful(revision)
            or HEX_40.fullmatch(revision["stdout"].strip()) is None
            or revision["stdout"].strip() != verifier["baseCommit"]
        ):
            raise EvaluationError("task image /testbed HEAD does not match the frozen base commit")

        canonicalized = run_process(
            [
                str(runtime),
                "exec",
                cid,
                "git",
                "-C",
                "/testbed",
                "reset",
                "--hard",
                verifier["baseCommit"],
            ],
            environment,
            arguments.engine_timeout,
        )
        result["baseCanonicalization"] = command_summary(canonicalized)
        if not successful(canonicalized):
            raise EvaluationError("task image tracked tree could not be reset to the frozen base")

        untracked_canonicalized = run_process(
            [
                str(runtime),
                "exec",
                cid,
                "git",
                "-C",
                "/testbed",
                "clean",
                "-ffdx",
            ],
            environment,
            arguments.engine_timeout,
        )
        result["untrackedCanonicalization"] = command_summary(untracked_canonicalized)
        if not successful(untracked_canonicalized):
            raise EvaluationError(
                "task image untracked and ignored files could not be removed"
            )

        clean = run_process(
            [
                str(runtime),
                "exec",
                cid,
                "git",
                "-C",
                "/testbed",
                "status",
                "--porcelain=v1",
                "--untracked-files=all",
            ],
            environment,
            arguments.engine_timeout,
        )
        result["cleanTreeCheck"] = command_summary(clean)
        if not successful(clean) or clean["stdout"]:
            raise EvaluationError("task image /testbed is not an exact clean base tree")

        preflight = run_process(
            [
                str(runtime),
                "exec",
                cid,
                "sh",
                "-c",
                "set -eu; files=$(/usr/bin/find /testbed -xdev -mindepth 1 -printf x | /usr/bin/wc -c); "
                "kib=$(/usr/bin/du -sk --apparent-size /testbed | /usr/bin/awk '{print $1}'); "
                "printf '%s %s\\n' \"$files\" \"$kib\"",
            ],
            environment,
            arguments.engine_timeout,
        )
        result["sizePreflight"] = command_summary(preflight)
        match = PREFLIGHT.fullmatch(preflight["stdout"].strip()) if successful(preflight) else None
        if match is None:
            raise EvaluationError("task image workspace size preflight failed")
        image_files = int(match.group(1))
        image_bytes = int(match.group(2)) * 1024
        if image_files > WORKSPACE_FILE_LIMIT or image_bytes > WORKSPACE_BYTE_LIMIT:
            raise EvaluationError("task image workspace exceeds the file or byte bound")

        cache_preflight = run_process(
            [
                str(runtime),
                "exec",
                cid,
                "sh",
                "-c",
                "set -eu; if [ ! -d /root/.m2/repository ]; then exit 42; fi; "
                "files=$(/usr/bin/find /root/.m2/repository -xdev -mindepth 1 "
                "-printf x | /usr/bin/wc -c); "
                "kib=$(/usr/bin/du -sk --apparent-size /root/.m2/repository "
                "| /usr/bin/awk '{print $1}'); "
                "printf '%s %s\\n' \"$files\" \"$kib\"",
            ],
            environment,
            arguments.engine_timeout,
        )
        result["mavenCachePreflight"] = command_summary(cache_preflight)
        image_cache_available = cache_preflight["exitCode"] != 42
        if not image_cache_available and hydrated_repository is None:
            raise EvaluationError(
                "task image does not contain /root/.m2/repository"
            )
        cache_match = (
            PREFLIGHT.fullmatch(cache_preflight["stdout"].strip())
            if successful(cache_preflight)
            else None
        )
        if image_cache_available and cache_match is None:
            raise EvaluationError("task image Maven repository preflight failed")
        cache_files = int(cache_match.group(1)) if cache_match is not None else 0
        cache_bytes = int(cache_match.group(2)) * 1024 if cache_match is not None else 0
        if cache_files > WORKSPACE_FILE_LIMIT or cache_bytes > WORKSPACE_BYTE_LIMIT:
            raise EvaluationError("task image Maven repository exceeds the file or byte bound")

        hydration_bytes = hydration["cacheBytes"] if hydration is not None else 0
        required_pre_copy_free_bytes = (
            image_bytes
            + cache_bytes
            + hydration_bytes
            + HOST_STORAGE_COPY_MARGIN
        )
        pre_copy_free_bytes = shutil.disk_usage(output).free
        result["hostStorage"]["preCopyFreeBytes"] = pre_copy_free_bytes
        result["hostStorage"][
            "requiredPreCopyFreeBytes"
        ] = required_pre_copy_free_bytes
        if pre_copy_free_bytes < required_pre_copy_free_bytes:
            raise EvaluationError(
                "insufficient host storage to materialize task workspace and Maven cache"
            )

        copied = run_process(
            [str(runtime), "cp", f"{cid}:/testbed/.", str(workspace)],
            environment,
            arguments.engine_timeout,
        )
        result["copyCommand"] = command_summary(copied)
        if not successful(copied):
            raise EvaluationError("task image workspace copy failed")
        if image_cache_available:
            cache_copied = run_process(
                [
                    str(runtime),
                    "cp",
                    f"{cid}:/root/.m2/repository/.",
                    str(maven_repository),
                ],
                environment,
                arguments.engine_timeout,
            )
            result["mavenCacheCopyCommand"] = command_summary(cache_copied)
            if not successful(cache_copied):
                raise EvaluationError("task image Maven repository copy failed")
        if hydrated_repository is not None:
            shutil.copytree(
                hydrated_repository,
                maven_repository,
                dirs_exist_ok=True,
                copy_function=shutil.copy2,
            )
        maven_settings = command_home / ".m2" / "settings.xml"
        maven_settings.write_bytes(maven_settings_bytes)
        maven_settings.chmod(0o600)
        result["mavenCachePolicy"]["applied"] = True
        git_directory = workspace / ".git"
        if git_directory.is_symlink() or not git_directory.is_dir():
            raise EvaluationError("copied workspace does not contain a real .git directory")
        tree_digest, files, total = snapshot_workspace(workspace)
        if files == 0:
            raise EvaluationError("copied workspace is empty")
        result["workspace"] = {
            "relativePath": "workspace",
            "treeSha256": tree_digest,
            "files": files,
            "bytes": total,
            "imagePreflightFiles": image_files,
            "imagePreflightBytes": image_bytes,
        }
        home_digest, home_files, home_bytes = snapshot_workspace(
            command_home, allow_symlinks=False
        )
        if home_files == 0:
            raise EvaluationError("copied task image Maven repository is empty")
        result["commandHome"] = {
            "relativePath": "agent-artifacts/execution-home",
            "mavenRepositoryRelativePath": (
                "agent-artifacts/execution-home/.m2/repository"
            ),
            "mavenSettingsRelativePath": (
                "agent-artifacts/execution-home/.m2/settings.xml"
            ),
            "mavenSettingsSha256": sha256_bytes(maven_settings_bytes),
            "treeSha256": home_digest,
            "files": home_files,
            "bytes": home_bytes,
            "imagePreflightFiles": cache_files,
            "imagePreflightBytes": cache_bytes,
        }
        result["prepared"] = True
    except EvaluationError as error:
        result["infrastructureFailure"] = str(error)
    finally:
        result["containerName"] = name
        result["cleanupVerified"] = cleanup_container(
            runtime, result["runtime"]["family"], cid, name, "polybench-workspace",
            create_attempted, environment, arguments.engine_timeout,
        )
        if not result["cleanupVerified"]:
            result["infrastructureFailure"] = (
                result["infrastructureFailure"] + "; "
                if result["infrastructureFailure"]
                else ""
            ) + "workspace container removal was not acknowledged"
        result["settled"] = bool(
            result["prepared"]
            and not result["infrastructureFailure"]
            and result["cleanupVerified"]
        )
        if not result["settled"]:
            result["prepared"] = False
        result["finishedAt"] = utc_now()
        result["durationMs"] = int(
            (time.monotonic() - arguments.started_monotonic) * 1000
        )
    return result, bool(result["settled"])


def parser() -> argparse.ArgumentParser:
    result = argparse.ArgumentParser(description=__doc__)
    result.add_argument("--materialized", required=True, type=Path)
    result.add_argument("--task", required=True)
    result.add_argument("--runtime", required=True)
    result.add_argument("--output", required=True, type=Path)
    result.add_argument("--pull", action="store_true")
    result.add_argument("--hydrated-maven-cache", type=Path)
    result.add_argument("--engine-timeout", type=int, default=300)
    result.add_argument("--cpus", default="4")
    result.add_argument("--memory", default="12g")
    result.add_argument("--pids", type=int, default=2048)
    return result


def main() -> int:
    arguments = parser().parse_args()
    arguments.started_monotonic = time.monotonic()
    try:
        result, settled = prepare(arguments)
        write_result(arguments.output.absolute() / "preparation.json", result)
        print(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True))
        return 0 if settled else 2
    except (EvaluationError, OSError) as error:
        print(f"polybench-workspace: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
