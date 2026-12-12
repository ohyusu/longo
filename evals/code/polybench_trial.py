#!/usr/bin/env python3
"""Run one Agent adapter and independently verify its PolyBench candidate patch."""

from __future__ import annotations

import argparse
import json
import os
import platform
import re
import shutil
import sys
import time
import uuid
from pathlib import Path, PurePosixPath
from types import SimpleNamespace
from typing import Any

from harnessbench import (
    BenchError,
    agent_duration,
    autonomous,
    process_passed,
    canonical_json,
    expand_argv,
    minimal_environment,
    run_process as run_adapter_process,
    trajectory_metrics,
    validate_trajectory,
)
from polybench_evaluator import (
    EvaluationError,
    PATCH_LIMIT,
    control_environment,
    evaluate,
    inside,
    load_contract,
    run_process as run_control_process,
    runtime_family,
    runtime_path,
    sha256_bytes,
    sha256_file,
    successful,
    utc_now,
    unique_object,
    validate_resource_limits,
    validate_timeout,
    write_result,
)
from polybench_workspace import prepare, snapshot_workspace


PATH_LIMIT = 4096
PATH_COUNT_LIMIT = 4096
CAPTURE_LIMIT = 2 * 1024 * 1024
IDENTITY_LIMIT = 1024
ENVIRONMENT_NAME = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")
RUNTIME_CONTROL_ENVIRONMENT = frozenset({
    "DOCKER_HOST",
    "DOCKER_CONTEXT",
    "DOCKER_CONFIG",
    "DOCKER_CERT_PATH",
    "DOCKER_TLS_VERIFY",
    "CONTAINER_HOST",
    "CONTAINER_CONNECTION",
    "CONTAINER_SSHKEY",
    "SSH_AUTH_SOCK",
    "XDG_RUNTIME_DIR",
})


def agent_resource_receipt(artifacts: Path, cpus: str, memory: str, pids: int) -> dict[str, Any]:
    """Read executor-owned evidence, outside every workload-writable mount."""
    path = artifacts / "execution-control" / "oci-resource-profile.json"
    if path.is_symlink() or not path.is_file() or path.stat().st_size > 4096:
        raise EvaluationError("Agent OCI resource receipt is absent or invalid")
    try:
        receipt = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_object)
    except (OSError, ValueError) as error:
        raise EvaluationError("Agent OCI resource receipt cannot be read") from error
    expected = {"cpus": cpus, "memory": memory, "pids": pids}
    expected_argv = [f"--pids-limit={pids}", f"--memory={memory}", f"--cpus={cpus}"]
    if (not isinstance(receipt, dict) or receipt.get("schemaVersion") != 1
            or receipt.get("resources") != expected or receipt.get("ociArguments") != expected_argv
            or not isinstance(receipt.get("containerId"), str)
            or re.fullmatch(r"[a-f0-9]{64}", receipt["containerId"]) is None):
        raise EvaluationError("Agent OCI resource receipt does not match the trial envelope")
    return {"status": "APPLIED", "resources": expected, "receiptSha256": sha256_file(path)}


def strict_argv(value: str) -> list[str]:
    try:
        parsed = json.loads(value, object_pairs_hook=unique_object)
    except json.JSONDecodeError as error:
        raise EvaluationError(f"--adapter-argv must be strict JSON: {error}") from error
    if (
        not isinstance(parsed, list)
        or not parsed
        or len(parsed) > 256
        or sum(len(item.encode("utf-8")) for item in parsed if isinstance(item, str))
        > 256 * 1024
        or any(
            not isinstance(item, str)
            or not item
            or "\0" in item
            or len(item.encode("utf-8")) > 64 * 1024
            for item in parsed
        )
    ):
        raise EvaluationError("--adapter-argv must be a bounded non-empty string array")
    return parsed


def adapter_runtime_environment(
    runtime: Path,
    family: str,
    engine_environment: dict[str, str],
    engine_timeout: int,
) -> dict[str, str]:
    """Preserve only the OCI client's transport identity across the hermetic Agent HOME."""
    result = {
        name: value
        for name, value in engine_environment.items()
        if name in RUNTIME_CONTROL_ENVIRONMENT
    }
    if family != "podman" or "CONTAINER_HOST" in result:
        return result

    connections = run_control_process(
        [str(runtime), "system", "connection", "list", "--format", "json"],
        engine_environment,
        engine_timeout,
        256 * 1024,
    )
    if not successful(connections):
        return result
    try:
        decoded = json.loads(connections["stdout"], object_pairs_hook=unique_object)
    except (json.JSONDecodeError, ValueError):
        return result
    if not isinstance(decoded, list):
        return result
    defaults = [
        item for item in decoded
        if isinstance(item, dict) and item.get("Default") is True
    ]
    if len(defaults) != 1:
        return result
    selected = defaults[0]
    uri = selected.get("URI")
    identity = selected.get("Identity")
    if isinstance(uri, str) and uri and "\0" not in uri:
        result["CONTAINER_HOST"] = uri
    if isinstance(identity, str) and identity and "\0" not in identity:
        result["CONTAINER_SSHKEY"] = identity
    return result


def validate_trial_arguments(arguments: argparse.Namespace) -> None:
    validate_timeout(arguments.wall_clock_seconds, 1, 7200, "--wall-clock-seconds")
    validate_timeout(arguments.test_timeout_seconds, 1, 7200, "--test-timeout-seconds")
    validate_timeout(arguments.engine_timeout, 1, 300, "--engine-timeout")
    validate_resource_limits(arguments.cpus, arguments.memory, arguments.pids)
    if arguments.network_policy != "none":
        raise EvaluationError("--network-policy must be none")
    for name in (
        "task",
        "harness",
        "harness_revision",
        "variant",
        "model",
        "provider_fingerprint",
        "execution_profile",
    ):
        value = getattr(arguments, name)
        if (
            not isinstance(value, str)
            or not value
            or "\0" in value
            or len(value.encode("utf-8")) > IDENTITY_LIMIT
        ):
            raise EvaluationError(
                f"--{name.replace('_', '-')} must be non-empty bounded text"
            )
    if type(arguments.seed) is not int:
        raise EvaluationError("--seed must be an integer")
    experiment_values = (
        arguments.experiment_id,
        arguments.experiment_variable,
        arguments.experiment_arm,
    )
    if any(value is not None for value in experiment_values):
        if not all(
            isinstance(value, str)
            and re.fullmatch(r"[a-z0-9][a-z0-9._-]{0,127}", value) is not None
            for value in experiment_values
        ):
            raise EvaluationError(
                "experiment id, variable and arm must be supplied together as bounded stable identifiers"
            )
    allowed = arguments.allow_env
    if (
        not isinstance(allowed, list)
        or len(allowed) > 128
        or len(set(allowed)) != len(allowed)
        or any(
            not isinstance(name, str) or ENVIRONMENT_NAME.fullmatch(name) is None
            for name in allowed
        )
    ):
        raise EvaluationError(
            "--allow-env must contain unique portable environment variable names"
        )


def exact_git(workspace: Path, output: Path) -> tuple[Path, dict[str, str]]:
    executable = shutil.which("git")
    if executable is None:
        raise EvaluationError("git is required to extract a candidate patch")
    git = Path(executable).resolve(strict=True)
    if not git.is_file() or not os.access(git, os.X_OK):
        raise EvaluationError("git must resolve to an executable regular file")
    try:
        git.relative_to(workspace)
        raise EvaluationError("git executable must remain outside the Agent workspace")
    except ValueError:
        pass
    environment = control_environment()
    git_home = output / "git-control-home"
    git_home.mkdir(mode=0o700)
    environment["HOME"] = str(git_home)
    environment["GIT_CONFIG_GLOBAL"] = os.devnull
    environment["GIT_CONFIG_NOSYSTEM"] = "1"
    environment["GIT_ATTR_NOSYSTEM"] = "1"
    environment["GIT_LITERAL_PATHSPECS"] = "1"
    environment["GIT_OPTIONAL_LOCKS"] = "0"
    environment["GIT_TERMINAL_PROMPT"] = "0"
    return git, environment


def exact_adapter_command(
    argv: list[str], workspace: Path
) -> tuple[list[str], dict[str, Any]]:
    candidate = argv[0]
    resolved_value = shutil.which(candidate) if "/" not in candidate else candidate
    if resolved_value is None:
        raise EvaluationError("Agent adapter executable was not found")
    executable = Path(resolved_value).resolve(strict=True)
    if not executable.is_file() or not os.access(executable, os.X_OK):
        raise EvaluationError("Agent adapter must resolve to an executable regular file")
    try:
        executable.relative_to(workspace)
        raise EvaluationError("Agent adapter executable must remain outside its workspace")
    except ValueError:
        pass
    inputs: list[dict[str, Any]] = []
    for index, argument in enumerate(argv[1:], start=1):
        candidate_input = Path(argument)
        if not candidate_input.is_absolute() or not candidate_input.exists():
            continue
        resolved_input = candidate_input.resolve(strict=True)
        if not resolved_input.is_file() or candidate_input.is_symlink():
            continue
        try:
            resolved_input.relative_to(workspace)
            raise EvaluationError("Agent adapter input must remain outside its workspace")
        except ValueError:
            pass
        inputs.append({
            "argvIndex": index,
            "path": str(resolved_input),
            "sha256": sha256_file(resolved_input),
        })
    return [str(executable), *argv[1:]], {
        "path": str(executable),
        "sha256": sha256_file(executable),
        "inputs": inputs,
    }


def git_command(git: Path, workspace: Path, *arguments: str) -> list[str]:
    return [
        str(git),
        "--git-dir=" + str(workspace / ".git"),
        "--work-tree=" + str(workspace),
        "-c",
        "core.fsmonitor=false",
        "-c",
        "core.hooksPath=/dev/null",
        "-C",
        str(workspace),
        *arguments,
    ]


def complete_stdout(result: dict[str, Any], where: str) -> str:
    if not successful(result):
        raise EvaluationError(f"{where} failed")
    encoded = result["stdout"].encode("utf-8")
    if result.get("stdoutUtf8Valid") is not True or result["stdoutBytes"] != len(encoded):
        raise EvaluationError(f"{where} output is not complete strict UTF-8")
    return result["stdout"]


def parse_paths(value: str, where: str) -> list[str]:
    paths = [item for item in value.split("\0") if item]
    if len(paths) > PATH_COUNT_LIMIT or len(set(paths)) != len(paths):
        raise EvaluationError(f"{where} path set is duplicate or exceeds its bound")
    for path in paths:
        pure = PurePosixPath(path)
        if (
            not path
            or len(path.encode("utf-8")) > PATH_LIMIT
            or pure.is_absolute()
            or any(part in {"", ".", ".."} for part in pure.parts)
            or pure.parts[0] == ".git"
        ):
            raise EvaluationError(f"{where} contains an unsafe workspace path")
    return paths


def hidden_test_paths(test_patch: str) -> list[str]:
    paths: set[str] = set()
    for line in test_patch.splitlines():
        if not line.startswith("diff --git a/") or " b/" not in line:
            continue
        left, right = line[len("diff --git a/"):].rsplit(" b/", 1)
        paths.add(left)
        paths.add(right)
    if not paths:
        raise EvaluationError("verifier test patch exposes no attributable changed path")
    return sorted(paths)


def production_only(paths: list[str]) -> bool:
    """Fixed Java source scope for this Maven benchmark, including nested modules."""
    def allowed(name: str) -> bool:
        path = PurePosixPath(name)
        return (not path.is_absolute() and path.as_posix() == name and ".." not in path.parts
                and path.suffix == ".java"
                and not {"test", "tests", "target", "build", ".git", "generated-sources"}.intersection(path.parts)
                and any(path.parts[i:i+3] == ("src", "main", "java") for i in range(len(path.parts) - 3)))
    return bool(paths) and all(map(allowed, paths))


def extract_candidate(
    workspace: Path,
    output: Path,
    verifier: dict[str, Any],
    engine_timeout: int,
) -> tuple[Path | None, dict[str, Any]]:
    git, environment = exact_git(workspace, output)
    head = run_control_process(
        git_command(git, workspace, "rev-parse", "--verify", "HEAD"),
        environment,
        engine_timeout,
    )
    if complete_stdout(head, "candidate HEAD check").strip() != verifier["baseCommit"]:
        raise EvaluationError("Agent workspace HEAD drifted from the frozen base commit")
    staged_names = complete_stdout(
        run_control_process(
            git_command(
                git,
                workspace,
                "diff",
                "--cached",
                "--name-only",
                "-z",
                "--no-ext-diff",
                "HEAD",
                "--",
            ),
            environment,
            engine_timeout,
        ),
        "staged candidate path enumeration",
    )
    if parse_paths(staged_names, "staged candidate"):
        raise EvaluationError("Agent workspace index tree drifted from the frozen base commit")
    tracked_names = complete_stdout(
        run_control_process(
            git_command(
                git,
                workspace,
                "diff",
                "--name-only",
                "-z",
                "--no-ext-diff",
                "--no-textconv",
                "HEAD",
                "--",
            ),
            environment,
            engine_timeout,
        ),
        "tracked candidate path enumeration",
    )
    untracked_names = complete_stdout(
        run_control_process(
            git_command(
                git,
                workspace,
                "ls-files",
                "-z",
                "--others",
                "--exclude-standard",
            ),
            environment,
            engine_timeout,
        ),
        "untracked candidate path enumeration",
    )
    paths = sorted(set(
        parse_paths(tracked_names, "tracked candidate")
        + parse_paths(untracked_names, "untracked candidate")
    ))
    hidden = hidden_test_paths(verifier["testPatch"])
    hidden_overlap = sorted(set(paths) & set(hidden))
    tracked_patch = run_control_process(
        git_command(
            git,
            workspace,
            "diff",
            "--binary",
            "--full-index",
            "--no-ext-diff",
            "--no-textconv",
            "HEAD",
            "--",
        ),
        environment,
        engine_timeout,
        PATCH_LIMIT,
    )
    patch_parts = [complete_stdout(tracked_patch, "tracked candidate patch")]
    for path in parse_paths(untracked_names, "untracked candidate"):
        untracked = run_control_process(
            git_command(
                git,
                workspace,
                "diff",
                "--no-index",
                "--binary",
                "--full-index",
                "--no-ext-diff",
                "--no-textconv",
                "--",
                "/dev/null",
                path,
            ),
            environment,
            engine_timeout,
            PATCH_LIMIT,
        )
        if (
            untracked["startError"] is not None
            or untracked["timedOut"]
            or untracked["exitCode"] not in {0, 1}
            or untracked.get("stdoutUtf8Valid") is not True
            or untracked["stdoutBytes"] != len(untracked["stdout"].encode("utf-8"))
        ):
            raise EvaluationError("untracked candidate patch extraction failed")
        patch_parts.append(untracked["stdout"])
    patch = "".join(patch_parts).encode("utf-8")
    if len(patch) > PATCH_LIMIT:
        raise EvaluationError("candidate patch exceeds the evaluator patch bound")
    evidence = {
        "git": {"path": str(git), "sha256": sha256_file(git)},
        "baseCommit": verifier["baseCommit"],
        "paths": paths,
        "hiddenTestPaths": hidden,
        "hiddenTestOverlap": hidden_overlap,
        "productionSourcesOnly": production_only(paths),
        "pathPolicyPassed": not hidden_overlap and production_only(paths),
        "bytes": len(patch),
        "sha256": sha256_bytes(patch) if patch else "",
    }
    if not patch:
        return None, evidence
    patch_path = output / "candidate.patch"
    with patch_path.open("xb") as stream:
        stream.write(patch)
    try:
        patch_path.chmod(0o600)
    except OSError:
        pass
    return patch_path, evidence


def run_trial(arguments: argparse.Namespace) -> tuple[dict[str, Any], bool]:
    validate_trial_arguments(arguments)
    started_monotonic = time.monotonic()
    materialized = arguments.materialized.resolve(strict=True)
    metadata, verifier, metadata_digest, task_digest = load_contract(
        materialized,
        arguments.task,
    )
    runtime = runtime_path(arguments.runtime, materialized)
    output = arguments.output.absolute()
    if output.exists():
        raise EvaluationError(f"output already exists; refusing overwrite: {output}")
    if not output.parent.is_dir():
        raise EvaluationError("--output parent must already exist")
    if inside(output.parent.resolve() / output.name, materialized):
        raise EvaluationError("--output must remain outside the materialized corpus")
    output.mkdir(mode=0o700)
    adapter_argv = strict_argv(arguments.adapter_argv)
    prompt = (materialized / "prompts" / f"{arguments.task}.md").resolve(strict=True)
    try:
        prompt.relative_to(materialized)
    except ValueError as error:
        raise EvaluationError("task prompt escapes the materialized corpus") from error
    prompt_size = prompt.stat().st_size
    if prompt_size <= 0 or prompt_size > 2 * 1024 * 1024:
        raise EvaluationError("task prompt must be non-empty bounded text")
    prompt_bytes = prompt.read_bytes()
    if b"\0" in prompt_bytes:
        raise EvaluationError("task prompt must be non-empty bounded text")
    try:
        prompt_bytes.decode("utf-8")
    except UnicodeDecodeError as error:
        raise EvaluationError("task prompt must be strict UTF-8") from error

    preparation_arguments = SimpleNamespace(
        materialized=materialized,
        task=arguments.task,
        runtime=arguments.runtime,
        output=output / "preparation",
        pull=arguments.pull,
        hydrated_maven_cache=getattr(arguments, "hydrated_maven_cache", None),
        engine_timeout=arguments.engine_timeout,
        cpus=arguments.cpus,
        memory=arguments.memory,
        pids=arguments.pids,
        started_monotonic=time.monotonic(),
    )
    preparation, prepared = prepare(preparation_arguments)
    write_result(output / "preparation" / "preparation.json", preparation)
    if not prepared:
        result = {
            "schemaVersion": 1,
            "trial": "longo-polybench-product-v1",
            "startedAt": utc_now(),
            "finishedAt": utc_now(),
            "taskId": arguments.task,
            "settled": False,
            "infrastructureFailure": "task workspace preparation did not settle",
            "productCompleted": False,
            "behaviorResolved": False,
            "preparation": preparation,
            "verifiedTaskSuccess": False,
            "modelResults": 0,
        }
        return result, False

    workspace = output / "preparation" / "workspace"
    git_metadata_before, git_metadata_files, git_metadata_bytes = snapshot_workspace(
        workspace / ".git", ignored_relative_paths=frozenset({"index"})
    )
    trajectory = output / "trajectory.jsonl"
    run_id = str(uuid.uuid4())
    environment = minimal_environment(output, arguments.allow_env)
    runtime_control = adapter_runtime_environment(
        runtime,
        runtime_family(arguments.runtime),
        control_environment(),
        arguments.engine_timeout,
    )
    environment.update(runtime_control)
    product_state = output / "product-state"
    product_state.mkdir(mode=0o700)
    environment.update({
        "HARNESSBENCH_RUN_ID": run_id,
        "HARNESSBENCH_TASK_ID": arguments.task,
        "HARNESSBENCH_WORKSPACE": str(workspace),
        "HARNESSBENCH_PROMPT_FILE": str(prompt),
        "HARNESSBENCH_TRAJECTORY_FILE": str(trajectory),
        "HARNESSBENCH_MODEL_ID": arguments.model,
        "HARNESSBENCH_SEED": str(arguments.seed),
        "HARNESSBENCH_EXECUTION_PROFILE": arguments.execution_profile,
        "HARNESSBENCH_NETWORK_POLICY": arguments.network_policy,
        "HARNESSBENCH_HARNESS_ID": arguments.harness,
        "HARNESSBENCH_HARNESS_REVISION": arguments.harness_revision,
        "HARNESSBENCH_VARIANT": arguments.variant,
        "LONGO_COMMAND_CONTAINER_RUNTIME": arguments.runtime,
        "LONGO_COMMAND_CONTAINER_IMAGE": verifier["image"],
        "LONGO_COMMAND_CONTAINER_PLATFORM": metadata["evaluator"]["architecture"],
        "LONGO_COMMAND_CONTAINER_WORKSPACE_PATH": "/testbed",
        "LONGO_COMMAND_CONTAINER_CPUS": arguments.cpus,
        "LONGO_COMMAND_CONTAINER_MEMORY": arguments.memory,
        "LONGO_COMMAND_CONTAINER_PIDS": str(arguments.pids),
        "LONGO_ARTIFACT_DIRECTORY": str(
            output / "preparation" / "agent-artifacts"
        ),
        # Product state must be trial-owned explicitly. A hermetic shell HOME
        # does not redefine the JVM user.home property on every platform.
        "LONGO_SESSION_DIRECTORY": str(product_state / "sessions"),
        "LONGO_PRODUCT_STATE_FILE": str(product_state / "ui.json"),
    })
    values = {
        "workspace": str(workspace),
        "prompt": str(prompt),
        "trajectory": str(trajectory),
        "output": str(output),
    }
    expanded_adapter, adapter_program = exact_adapter_command(
        expand_argv(adapter_argv, values), workspace
    )
    adapter = run_adapter_process(
        expanded_adapter,
        workspace,
        environment,
        arguments.wall_clock_seconds,
        CAPTURE_LIMIT,
        output,
        "adapter",
    )
    trajectory_validation, events = validate_trajectory(
        trajectory,
        run_id,
        4 * 1024 * 1024,
    )
    metrics = trajectory_metrics(events, trajectory_valid=trajectory_validation["valid"])
    agent_duration_ms, agent_duration_source = agent_duration(
        metrics, adapter["durationMs"],
    )
    infrastructure_failure = ""
    if adapter.get("startError") is not None:
        infrastructure_failure = "Agent adapter could not be started"
    resource_receipt: dict[str, Any] = {"status": "UNVERIFIED"}
    try:
        resource_receipt = agent_resource_receipt(
            output / "preparation" / "agent-artifacts", arguments.cpus, arguments.memory, arguments.pids
        )
    except EvaluationError as error:
        infrastructure_failure = infrastructure_failure or str(error)
    candidate_path: Path | None = None
    candidate: dict[str, Any] = {
        "paths": [],
        "hiddenTestPaths": hidden_test_paths(verifier["testPatch"]),
        "hiddenTestOverlap": [],
        "productionSourcesOnly": False,
        "pathPolicyPassed": False,
        "gitMetadata": {
            "beforeSha256": git_metadata_before,
            "afterSha256": "",
            "files": git_metadata_files,
            "bytes": git_metadata_bytes,
            "unchanged": False,
        },
        "bytes": 0,
        "sha256": "",
    }
    verification: dict[str, Any] | None = None
    if not infrastructure_failure:
        try:
            git_metadata_after, _, _ = snapshot_workspace(
                workspace / ".git", ignored_relative_paths=frozenset({"index"})
            )
            if git_metadata_after != git_metadata_before:
                candidate["gitMetadata"]["afterSha256"] = git_metadata_after
                candidate["pathPolicyPassed"] = False
            else:
                candidate_path, candidate = extract_candidate(
                    workspace,
                    output,
                    verifier,
                    arguments.engine_timeout,
                )
                candidate["gitMetadata"] = {
                    "beforeSha256": git_metadata_before,
                    "afterSha256": git_metadata_after,
                    "files": git_metadata_files,
                    "bytes": git_metadata_bytes,
                    "unchanged": True,
                    "volatileIndexBytesExcluded": True,
                    "indexTreeMatchesHead": True,
                }
            if candidate_path is not None:
                evaluator_arguments = SimpleNamespace(
                    materialized=materialized,
                    task=arguments.task,
                    patch=candidate_path,
                    runtime=arguments.runtime,
                    output=output / "verification.json",
                    pull=False,
                    hydrated_maven_cache=getattr(
                        arguments, "hydrated_maven_cache", None
                    ),
                    timeout=arguments.test_timeout_seconds,
                    engine_timeout=arguments.engine_timeout,
                    cpus=arguments.cpus,
                    memory=arguments.memory,
                    pids=arguments.pids,
                )
                verification, verification_settled = evaluate(evaluator_arguments)
                write_result(output / "verification.json", verification)
                if not verification_settled:
                    infrastructure_failure = "independent task verification did not settle"
        except EvaluationError as error:
            infrastructure_failure = str(error)

    adapter_ok = process_passed(adapter)
    completed = bool(
        trajectory_validation.get("valid")
        and events
        and events[-1].get("type") == "run.completed"
    )
    model_requests = sum(event.get("type") == "model.request" for event in events)
    model_responses = sum(event.get("type") == "model.response" for event in events)
    usage_evidence_accepted = any(
        event.get("type") == "usage"
        and event.get("inputTokensReported") is True
        and event.get("outputTokensReported") is True
        and event.get("inputTokens", 0) + event.get("outputTokens", 0) > 0
        for event in events
    )
    model_evidence_accepted = bool(
        arguments.model_executed
        and trajectory_validation.get("valid") is True
        and model_requests > 0
        and model_requests == model_responses
        and usage_evidence_accepted
    )
    behavior_resolved = bool(
        verification is not None
        and verification.get("resolved") is True
        and candidate.get("pathPolicyPassed") is True
    )
    verified_success = bool(
        not infrastructure_failure
        and adapter_ok
        and completed
        and model_evidence_accepted
        and behavior_resolved
        and autonomous(metrics)
    )
    experiment = (
        None
        if arguments.experiment_id is None
        else {
            "id": arguments.experiment_id,
            "variable": arguments.experiment_variable,
            "arm": arguments.experiment_arm,
        }
    )
    comparison_input = {
        "schemaVersion": 1,
        "corpusId": metadata["corpusId"],
        "taskId": arguments.task,
        "metadataSha256": metadata_digest,
        "taskContractSha256": task_digest,
        "promptSha256": sha256_bytes(prompt_bytes),
        "image": verifier["image"],
        "platform": metadata["evaluator"]["architecture"],
        "containerWorkspacePath": "/testbed",
        "model": arguments.model,
        "providerFingerprint": arguments.provider_fingerprint,
        "seed": arguments.seed,
        "harness": arguments.harness,
        "harnessRevision": arguments.harness_revision,
        "variant": arguments.variant,
        "executionProfile": arguments.execution_profile,
        "networkPolicy": arguments.network_policy,
        "modelExecutionDeclared": bool(arguments.model_executed),
        "allowedEnvironmentNames": sorted(arguments.allow_env),
        "runtimeControlEnvironmentNames": sorted(runtime_control),
        "adapterCommandTemplateSha256": sha256_bytes(canonical_json(adapter_argv)),
        "adapterProgramSha256": adapter_program["sha256"],
        "adapterInputsSha256": sha256_bytes(canonical_json(adapter_program["inputs"])),
        "runtimeSha256": preparation["runtime"]["sha256"],
        "engineVersionSha256": preparation["runtime"]["engineVersion"]["sha256"],
        "commandHomeSha256": preparation["commandHome"]["treeSha256"],
        "budgets": {
            "wallClockSeconds": arguments.wall_clock_seconds,
            "testTimeoutSeconds": arguments.test_timeout_seconds,
            "engineTimeoutSeconds": arguments.engine_timeout,
            "adapterCapturedOutputBytes": CAPTURE_LIMIT,
            "trajectoryBytes": 4 * 1024 * 1024,
            "cpus": arguments.cpus,
            "memory": arguments.memory,
            "pids": arguments.pids,
        },
        "host": {
            "system": platform.system(),
            "release": platform.release(),
            "machine": platform.machine(),
            "python": platform.python_version(),
        },
        **({} if experiment is None else {"experiment": experiment}),
    }
    result = {
        "schemaVersion": 1,
        "trial": "longo-polybench-product-v1",
        "runId": run_id,
        "startedAt": preparation["startedAt"],
        "finishedAt": utc_now(),
        "agentDurationMs": agent_duration_ms,
        "agentDurationSource": agent_duration_source,
        "durationMs": int((time.monotonic() - started_monotonic) * 1000),
        "taskId": arguments.task,
        "corpus": {
            "id": metadata["corpusId"],
            "purpose": metadata["purpose"],
            "contamination": metadata["contamination"],
        },
        "harness": {
            "id": arguments.harness,
            "revision": arguments.harness_revision,
            "variant": arguments.variant,
            **({} if experiment is None else {"experiment": experiment}),
        },
        "model": {
            "id": arguments.model,
            "providerFingerprint": arguments.provider_fingerprint,
            "executionClaimed": arguments.model_executed,
            "requestEvents": model_requests,
            "responseEvents": model_responses,
            "usageEvidenceAccepted": usage_evidence_accepted,
            "executionEvidence": (
                "operator-declaration+balanced-adapter-trajectory+reported-input-output-usage"
            ),
            "evidenceAccepted": model_evidence_accepted,
            "cryptographicallyVerified": False,
        },
        "agentResourceReceipt": resource_receipt,
        "runLimitsReceipt": {
            "scheme": "retained-run-limits-executor-binding-v1",
            "trajectorySha256": trajectory_validation.get("sha256"),
            "adapterExecutableSha256": comparison_input["adapterProgramSha256"],
            "adapterInputsSha256": comparison_input["adapterInputsSha256"],
            "observation": metrics["runLimitsEvidence"],
        },
        "adapterProgram": adapter_program,
        "comparisonInput": comparison_input,
        "comparisonFingerprint": sha256_bytes(canonical_json(comparison_input)),
        "allowedEnvironmentNames": sorted(arguments.allow_env),
        "runtimeControlEnvironmentNames": sorted(runtime_control),
        "preparation": preparation,
        "adapter": adapter,
        "trajectory": trajectory_validation,
        "metrics": metrics,
        "candidate": candidate,
        "verification": verification,
        "behaviorResolved": behavior_resolved,
        "productCompleted": completed,
        "verifiedTaskSuccess": verified_success,
        "modelResults": 1 if model_evidence_accepted else 0,
        "settled": not infrastructure_failure,
        "infrastructureFailure": infrastructure_failure,
    }
    return result, not infrastructure_failure


def parser() -> argparse.ArgumentParser:
    result = argparse.ArgumentParser(description=__doc__)
    result.add_argument("--materialized", required=True, type=Path)
    result.add_argument("--task", required=True)
    result.add_argument("--runtime", required=True)
    result.add_argument("--output", required=True, type=Path)
    result.add_argument("--adapter-argv", required=True)
    result.add_argument("--harness", required=True)
    result.add_argument("--harness-revision", required=True)
    result.add_argument("--variant", required=True)
    result.add_argument("--experiment-id")
    result.add_argument("--experiment-variable")
    result.add_argument("--experiment-arm")
    result.add_argument("--model", required=True)
    result.add_argument("--provider-fingerprint", required=True)
    result.add_argument("--seed", type=int, default=0)
    result.add_argument("--execution-profile", default="polybench-unattended")
    result.add_argument("--network-policy", default="none")
    result.add_argument("--allow-env", action="append", default=[])
    result.add_argument(
        "--model-executed",
        action="store_true",
        help=(
            "declare that the trusted adapter executed the named model; this is bound "
            "to balanced request/response events and reported nonzero input/output usage, "
            "but is not a cryptographic Provider proof"
        ),
    )
    result.add_argument("--pull", action="store_true")
    result.add_argument("--hydrated-maven-cache", type=Path)
    result.add_argument("--wall-clock-seconds", type=int, default=1800)
    result.add_argument("--test-timeout-seconds", type=int, default=1800)
    result.add_argument("--engine-timeout", type=int, default=300)
    result.add_argument("--cpus", default="4")
    result.add_argument("--memory", default="12g")
    result.add_argument("--pids", type=int, default=2048)
    return result


def main() -> int:
    arguments = parser().parse_args()
    try:
        result, settled = run_trial(arguments)
        write_result(arguments.output.absolute() / "trial.json", result)
        print(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True))
        return 0 if settled else 2
    except (BenchError, EvaluationError, OSError) as error:
        print(f"polybench-trial: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
