#!/usr/bin/env python3
"""Hydrate and freeze one task's Maven repository before offline evaluation."""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import sys
import tempfile
import time
import uuid
from pathlib import Path
from typing import Any

from polybench_evaluator import (
    EvaluationError,
    command_summary,
    control_environment,
    engine_identity,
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
from polybench_workspace import (
    PREFLIGHT,
    _local_image_id,
)
from polybench_hydration_artifact import (
    CACHE_BYTE_LIMIT,
    CACHE_FILE_LIMIT,
    HYDRATION_EVIDENCE,
    HydrationArtifactError,
    snapshot_cache,
)


HYDRATION_MAVEN_SETTINGS = b"""<?xml version="1.0" encoding="UTF-8"?>
<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0"
          xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
          xsi:schemaLocation="http://maven.apache.org/SETTINGS/1.0.0 https://maven.apache.org/xsd/settings-1.0.0.xsd">
  <mirrors>
    <mirror>
      <id>compileflow-central</id>
      <name>CompileFlow dependency hydration mirror</name>
      <url>https://repo.maven.apache.org/maven2</url>
      <mirrorOf>*</mirrorOf>
    </mirror>
  </mirrors>
  <profiles>
    <profile>
      <id>compileflow-hydration</id>
      <repositories>
        <repository>
          <id>central</id>
          <url>https://repo.maven.apache.org/maven2</url>
          <releases><enabled>true</enabled><updatePolicy>never</updatePolicy><checksumPolicy>fail</checksumPolicy></releases>
          <snapshots><enabled>false</enabled></snapshots>
        </repository>
      </repositories>
      <pluginRepositories>
        <pluginRepository>
          <id>central-plugins</id>
          <url>https://repo.maven.apache.org/maven2</url>
          <releases><enabled>true</enabled><updatePolicy>never</updatePolicy><checksumPolicy>fail</checksumPolicy></releases>
          <snapshots><enabled>false</enabled></snapshots>
        </pluginRepository>
      </pluginRepositories>
    </profile>
  </profiles>
  <activeProfiles><activeProfile>compileflow-hydration</activeProfile></activeProfiles>
</settings>
"""
HEX_64 = re.compile(r"[0-9a-f]{64}")
HOST_STORAGE_START_MINIMUM = 1024 * 1024 * 1024
HOST_STORAGE_COPY_MARGIN = 512 * 1024 * 1024
EVIDENCE_RESERVE_BYTES = 8 * 1024 * 1024
HYDRATION_COMMAND_OUTPUT_LIMIT = 512 * 1024


def reserve_evidence_space(path: Path) -> None:
    with path.open("xb") as stream:
        remaining = EVIDENCE_RESERVE_BYTES
        chunk = b"\0" * (1024 * 1024)
        while remaining:
            written = min(remaining, len(chunk))
            stream.write(chunk[:written])
            remaining -= written
        stream.flush()
        os.fsync(stream.fileno())


def write_result_using_reserve(
    reserve: Path, target: Path, result: dict[str, Any]
) -> None:
    """Persist evidence without requiring a second allocation after hydration.

    The reserve is preallocated before the networked build. Overwriting it in
    place and renaming it keeps late ENOSPC failures diagnosable.
    """
    if target.exists():
        raise EvaluationError(f"output already exists; refusing overwrite: {target}")
    encoded = (
        json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True) + "\n"
    ).encode("utf-8")
    if len(encoded) > EVIDENCE_RESERVE_BYTES:
        raise EvaluationError("hydration evidence exceeds the reserved space")
    if not reserve.is_file() or reserve.is_symlink():
        raise EvaluationError("hydration evidence reserve is unavailable")
    with reserve.open("r+b") as stream:
        stream.seek(0)
        stream.write(encoded)
        stream.truncate(len(encoded))
        stream.flush()
        os.fsync(stream.fileno())
    reserve.replace(target)


def require_host_storage(path: Path, required: int, message: str) -> int:
    free = shutil.disk_usage(path).free
    if free < required:
        raise EvaluationError(message)
    return free


def parser() -> argparse.ArgumentParser:
    result = argparse.ArgumentParser(description=__doc__)
    result.add_argument("--materialized", required=True, type=Path)
    result.add_argument("--task", required=True)
    result.add_argument("--runtime", required=True)
    result.add_argument("--output", required=True, type=Path)
    result.add_argument("--pull", action="store_true")
    result.add_argument("--timeout", type=int, default=2400)
    result.add_argument("--engine-timeout", type=int, default=300)
    result.add_argument("--cpus", default="4")
    result.add_argument("--memory", default="12g")
    result.add_argument("--pids", type=int, default=2048)
    return result


def hydrate(arguments: argparse.Namespace) -> tuple[dict[str, Any], bool]:
    validate_timeout(arguments.timeout, 1, 7200, "--timeout")
    validate_timeout(arguments.engine_timeout, 1, 300, "--engine-timeout")
    validate_resource_limits(arguments.cpus, arguments.memory, arguments.pids)
    materialized = arguments.materialized.resolve(strict=True)
    metadata, verifier, metadata_digest, task_digest = load_contract(
        materialized, arguments.task
    )
    runtime = runtime_path(arguments.runtime, materialized)
    output = arguments.output.absolute()
    if output.exists():
        raise EvaluationError(f"output already exists; refusing overwrite: {output}")
    if not output.parent.is_dir():
        raise EvaluationError("--output parent must already exist")
    try:
        (output.parent.resolve() / output.name).relative_to(materialized)
        raise EvaluationError("--output must remain outside the materialized corpus")
    except ValueError:
        pass
    initial_free_bytes = require_host_storage(
        output.parent,
        HOST_STORAGE_START_MINIMUM,
        (
            "insufficient host storage for dependency hydration: at least 1 GiB "
            "must be free before container execution"
        ),
    )
    output.mkdir(mode=0o700)
    repository = output / "repository"
    repository.mkdir(mode=0o700)
    reserve = output / ".hydration-evidence-reserve"
    reserve_evidence_space(reserve)

    environment = control_environment()
    image = verifier["image"]
    family = runtime_family(arguments.runtime)
    run_id = str(uuid.uuid4())
    name = f"compileflow-polybench-hydrate-{run_id}"
    result: dict[str, Any] = {
        "schemaVersion": 1,
        "evidence": HYDRATION_EVIDENCE,
        "hydratorRevision": sha256_file(Path(__file__)),
        "runId": run_id,
        "startedAt": utc_now(),
        "finishedAt": "",
        "durationMs": 0,
        "taskId": verifier["id"],
        "repository": verifier["repository"],
        "baseCommit": verifier["baseCommit"],
        "image": image,
        "platform": metadata["evaluator"]["architecture"],
        "corpus": {
            "id": metadata["corpusId"],
            "metadataSha256": metadata_digest,
            "sourceSha256": metadata["source"]["sha256"],
            "selectedRecordsSha256": metadata["selection"]["selectedRecordsSha256"],
            "taskContractSha256": task_digest,
        },
        "runtime": {
            "path": str(runtime),
            "family": family,
            "sha256": sha256_file(runtime),
            "controlEnvironmentNames": sorted(environment),
            "engineVersion": None,
        },
        "network": {
            "phase": "dependency-hydration",
            "containerNetwork": "default",
            "mavenMirror": "https://repo.maven.apache.org/maven2",
            "hostMounts": [],
            "providerCredentialEnvironmentForwarded": [],
            "referencePatchForwarded": False,
        },
        "resourceLimits": {
            "cpus": arguments.cpus,
            "memory": arguments.memory,
            "pids": arguments.pids,
        },
        "hostStorage": {
            "initialFreeBytes": initial_free_bytes,
            "minimumStartFreeBytes": HOST_STORAGE_START_MINIMUM,
            "evidenceReserveBytes": EVIDENCE_RESERVE_BYTES,
            "cachePreflightBytes": 0,
            "preCopyFreeBytes": 0,
            "requiredPreCopyFreeBytes": 0,
        },
        "mavenSettingsSha256": sha256_bytes(HYDRATION_MAVEN_SETTINGS),
        "testPatchSha256": sha256_bytes(verifier["testPatch"].encode("utf-8")),
        "testCommandSha256": sha256_bytes(verifier["testCommand"].encode("utf-8")),
        "pullRequested": arguments.pull,
        "pullCommand": None,
        "imagePreflight": None,
        "localImageId": "",
        "containerCreateCommand": None,
        "containerCreated": False,
        "containerId": "",
        "baseRevisionCheck": None,
        "baseCanonicalization": None,
        "untrackedCanonicalization": None,
        "settingsCopyCommand": None,
        "testPatchCopyCommand": None,
        "testPatchCheck": None,
        "testPatchApply": None,
        "testPatchApplied": False,
        "hydrationCommand": None,
        "lastUpdatedCleanupCommand": None,
        "cachePreflight": None,
        "cacheCopyCommand": None,
        "cache": {
            "relativePath": "repository",
            "treeSha256": "",
            "files": 0,
            "bytes": 0,
            "lastUpdatedFiles": 0,
        },
        "cacheReady": False,
        "cleanupVerified": False,
        "settled": False,
        "infrastructureFailure": "",
        "referencePatchUsed": False,
        "modelWorkspaceUsed": False,
        "taskSuccessEvaluated": False,
        "modelResults": 0,
    }
    cid = ""
    create_attempted = False
    started_monotonic = time.monotonic()
    scratch = Path(tempfile.mkdtemp(prefix="compileflow-polybench-hydrate-"))
    settings = scratch / "settings.xml"
    test_patch = scratch / "test.patch"
    settings.write_bytes(HYDRATION_MAVEN_SETTINGS)
    settings.chmod(0o400)
    test_patch.write_text(verifier["testPatch"], encoding="utf-8")
    test_patch.chmod(0o400)
    try:
        result["runtime"]["engineVersion"] = engine_identity(
            runtime, family, environment, arguments.engine_timeout
        )
        if arguments.pull:
            pulled = run_process(
                [str(runtime), "pull", "--platform", result["platform"], image],
                environment,
                arguments.engine_timeout,
            )
            result["pullCommand"] = command_summary(pulled)
            if not successful(pulled):
                raise EvaluationError("digest-pinned hydration image pull failed")
        inspected = run_process(
            [str(runtime), "image", "inspect", image, "--format", "{{.Id}}"],
            environment,
            arguments.engine_timeout,
        )
        result["imagePreflight"] = command_summary(inspected)
        if not successful(inspected):
            raise EvaluationError("digest-pinned hydration image is unavailable locally")
        result["localImageId"] = _local_image_id(inspected["stdout"])
        create_attempted = True
        created = run_process(
            [
                str(runtime),
                "create",
                "--name",
                name,
                "--label",
                "io.github.ohyusu.longo.boundary=polybench-hydration",
                "--hostname",
                "compileflow-hydrate",
                "--platform",
                result["platform"],
                "--pull=never",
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
        if not successful(created) or HEX_64.fullmatch(candidate_cid) is None:
            raise EvaluationError("hydration container creation failed")
        cid = candidate_cid
        result["containerCreated"] = True
        result["containerId"] = cid
        started = run_process(
            [str(runtime), "start", cid], environment, arguments.engine_timeout
        )
        if not successful(started):
            raise EvaluationError("hydration container failed to start")
        revision = run_process(
            [str(runtime), "exec", cid, "git", "-C", "/testbed", "rev-parse", "--verify", "HEAD"],
            environment,
            arguments.engine_timeout,
        )
        result["baseRevisionCheck"] = command_summary(revision)
        if not successful(revision) or revision["stdout"].strip() != verifier["baseCommit"]:
            raise EvaluationError("hydration image base commit drifted")
        reset = run_process(
            [str(runtime), "exec", cid, "git", "-C", "/testbed", "reset", "--hard", verifier["baseCommit"]],
            environment,
            arguments.engine_timeout,
        )
        result["baseCanonicalization"] = command_summary(reset)
        if not successful(reset):
            raise EvaluationError("hydration base reset failed")
        clean = run_process(
            [str(runtime), "exec", cid, "git", "-C", "/testbed", "clean", "-ffdx"],
            environment,
            arguments.engine_timeout,
        )
        result["untrackedCanonicalization"] = command_summary(clean)
        if not successful(clean):
            raise EvaluationError("hydration base clean failed")
        mkdir = run_process(
            [str(runtime), "exec", cid, "mkdir", "-p", "/root/.m2/repository"],
            environment,
            arguments.engine_timeout,
        )
        if not successful(mkdir):
            raise EvaluationError("hydration Maven home creation failed")
        settings_copy = run_process(
            [str(runtime), "cp", str(settings), f"{cid}:/root/.m2/settings.xml"],
            environment,
            arguments.engine_timeout,
        )
        result["settingsCopyCommand"] = command_summary(settings_copy)
        if not successful(settings_copy):
            raise EvaluationError("hydration Maven settings copy failed")
        patch_copy = run_process(
            [str(runtime), "cp", str(test_patch), f"{cid}:/tmp/compileflow-test.patch"],
            environment,
            arguments.engine_timeout,
        )
        result["testPatchCopyCommand"] = command_summary(patch_copy)
        if not successful(patch_copy):
            raise EvaluationError("hydration test patch copy failed")
        patch_check = run_process(
            [str(runtime), "exec", cid, "git", "-C", "/testbed", "apply", "--check", "/tmp/compileflow-test.patch"],
            environment,
            arguments.engine_timeout,
        )
        result["testPatchCheck"] = command_summary(patch_check)
        if not successful(patch_check):
            raise EvaluationError("hydration test patch check failed")
        patch_apply = run_process(
            [str(runtime), "exec", cid, "git", "-C", "/testbed", "apply", "/tmp/compileflow-test.patch"],
            environment,
            arguments.engine_timeout,
        )
        result["testPatchApply"] = command_summary(patch_apply)
        if not successful(patch_apply):
            raise EvaluationError("hydration test patch apply failed")
        result["testPatchApplied"] = True
        hydrated = run_process(
            [
                str(runtime),
                "exec",
                cid,
                "bash",
                "-lc",
                "cd /testbed && " + verifier["testCommand"],
            ],
            environment,
            arguments.timeout,
            HYDRATION_COMMAND_OUTPUT_LIMIT,
        )
        result["hydrationCommand"] = command_summary(hydrated)
        if hydrated["startError"] is not None or hydrated["timedOut"]:
            raise EvaluationError("dependency hydration command did not complete")
        cleaned = run_process(
            [
                str(runtime),
                "exec",
                cid,
                "find",
                "/root/.m2/repository",
                "-type",
                "f",
                "-name",
                "*.lastUpdated",
                "-delete",
            ],
            environment,
            arguments.engine_timeout,
        )
        result["lastUpdatedCleanupCommand"] = command_summary(cleaned)
        if not successful(cleaned):
            raise EvaluationError("hydrated Maven failure-marker cleanup failed")
        preflight = run_process(
            [
                str(runtime),
                "exec",
                cid,
                "sh",
                "-c",
                "set -eu; files=$(/usr/bin/find /root/.m2/repository -xdev -mindepth 1 -printf x | /usr/bin/wc -c); "
                "kib=$(/usr/bin/du -sk --apparent-size /root/.m2/repository | /usr/bin/awk '{print $1}'); "
                "printf '%s %s\\n' \"$files\" \"$kib\"",
            ],
            environment,
            arguments.engine_timeout,
        )
        result["cachePreflight"] = command_summary(preflight)
        match = PREFLIGHT.fullmatch(preflight["stdout"].strip()) if successful(preflight) else None
        if match is None:
            raise EvaluationError("hydrated Maven repository preflight failed")
        if int(match.group(1)) > CACHE_FILE_LIMIT or int(match.group(2)) * 1024 > CACHE_BYTE_LIMIT:
            raise EvaluationError("hydrated Maven repository exceeds bounds")
        cache_bytes_estimate = int(match.group(2)) * 1024
        result["hostStorage"]["cachePreflightBytes"] = cache_bytes_estimate
        required_pre_copy_free_bytes = (
            cache_bytes_estimate + HOST_STORAGE_COPY_MARGIN
        )
        pre_copy_free_bytes = require_host_storage(
            output,
            required_pre_copy_free_bytes,
            "insufficient host storage to freeze hydrated Maven repository",
        )
        result["hostStorage"]["preCopyFreeBytes"] = pre_copy_free_bytes
        result["hostStorage"][
            "requiredPreCopyFreeBytes"
        ] = required_pre_copy_free_bytes
        copied = run_process(
            [str(runtime), "cp", f"{cid}:/root/.m2/repository/.", str(repository)],
            environment,
            arguments.engine_timeout,
        )
        result["cacheCopyCommand"] = command_summary(copied)
        if not successful(copied):
            raise EvaluationError("hydrated Maven repository copy failed")
        try:
            digest, files, total = snapshot_cache(repository)
        except HydrationArtifactError as error:
            raise EvaluationError(str(error)) from error
        if files <= 0:
            raise EvaluationError("hydrated Maven repository is empty")
        last_updated = sum(
            path.is_file() and path.name.endswith(".lastUpdated")
            for path in repository.rglob("*")
        )
        if last_updated:
            raise EvaluationError("hydrated Maven repository retains failure markers")
        result["cache"] = {
            "relativePath": "repository",
            "treeSha256": digest,
            "files": files,
            "bytes": total,
            "lastUpdatedFiles": 0,
        }
        result["cacheReady"] = True
    except EvaluationError as error:
        result["infrastructureFailure"] = str(error)
    finally:
        shutil.rmtree(scratch, ignore_errors=True)
        result["containerName"] = name
        result["cleanupVerified"] = cleanup_container(
            runtime, family, cid, name, "polybench-hydration",
            create_attempted, environment, arguments.engine_timeout,
        )
        if not result["cleanupVerified"]:
            result["infrastructureFailure"] = (
                result["infrastructureFailure"] + "; "
                if result["infrastructureFailure"]
                else ""
            ) + "hydration container removal was not acknowledged"
        result["settled"] = bool(
            result["cacheReady"]
            and result["cleanupVerified"]
            and not result["infrastructureFailure"]
        )
        result["finishedAt"] = utc_now()
        result["durationMs"] = int((time.monotonic() - started_monotonic) * 1000)
    return result, bool(result["settled"])


def main() -> int:
    arguments = parser().parse_args()
    try:
        evidence, settled = hydrate(arguments)
        output = arguments.output.absolute()
        write_result_using_reserve(
            output / ".hydration-evidence-reserve",
            output / "hydration.json",
            evidence,
        )
        print(json.dumps(evidence, ensure_ascii=False, indent=2, sort_keys=True))
        return 0 if settled else 2
    except (EvaluationError, OSError) as error:
        print(f"polybench-maven-hydration: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
